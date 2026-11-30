"""Run the bundled EfficientDet model on a local video and the selected athlete's hand region.

Input video must match the untrimmed joint recording's SHA-256 and decoded PTS.
Output JSONL reports source pixels and PTS for each sampled frame, including misses.
"""
import argparse
import bisect
from fractions import Fraction
import hashlib
import json
import math
from pathlib import Path
import subprocess
from tempfile import NamedTemporaryFile


def hand_region(points, w, h):
    if not points or len(points) != 33:
        return None
    def usable(p):
        return p["visibility"] >= .45 and 0 <= p["x"] <= 1 and 0 <= p["y"] <= 1
    def px(i):
        return points[i]["x"] * w, points[i]["y"] * h
    if not all(usable(points[i]) for i in (11, 12, 23, 24)):
        return None
    front = [px(i) for i in (11, 12, 23, 24)]
    torso = math.hypot(*[(front[0][a] + front[1][a] - front[2][a] - front[3][a])/2 for a in (0, 1)])
    wrists = {i: px(i) for i in (15, 16) if usable(points[i])}
    if not wrists or torso < 8 or min(w, h) < 32:
        return None
    xs, ys = zip(*wrists.values())
    side = min(min(w,h), max(32, round(max(max(xs)-min(xs), max(ys)-min(ys)) + 4.5 * torso)))
    x = min(w-side, max(0, round(sum(xs)/len(xs) - side/2)))
    y = min(h-side, max(0, round(sum(ys)/len(ys) - side/2)))
    return x, y, side, wrists, torso


def choose_racket(boxes, wrists, torso):
    best, hand, best_rank = None, None, -math.inf
    for candidate in boxes:
        x0,y0,x1,y1 = candidate["box_px"]
        if not .4 * torso <= math.hypot(x1-x0, y1-y0) <= 3.2 * torso:
            continue
        distances = {i: math.hypot(max(x0-x, x-x1, 0), max(y0-y, y-y1, 0)) for i,(x,y) in wrists.items()}
        closest = min(distances, key=distances.get)
        gap = distances[closest] / torso
        score = candidate["score"]
        if gap > .75 or (gap > .45 and score < .50):
            continue
        if score - .3 * gap > best_rank:
            best_rank, best = score - .3 * gap, candidate
            hand = closest if gap <= .45 else None
    return best, hand


def run(video, recording, model, output):
    import mediapipe as mp
    import numpy as np
    from mediapipe.tasks.python import BaseOptions
    from mediapipe.tasks.python.vision import ObjectDetector, ObjectDetectorOptions

    idx = json.loads((recording/"index.json").read_text())
    with video.open("rb") as f:
        sha = hashlib.file_digest(f, "sha256").hexdigest()
    if sha != idx["source_sha256"]:
        raise ValueError("Video differs from recorded source")
    frames = {}
    for chunk in idx["chunks"]:
        name = chunk["file_name"]
        if Path(name).name != name:
            raise ValueError("Expected a local joint chunk")
        payload = json.loads((recording/name).read_text())
        if (payload["source_sha256"], payload["capture_id"]) != (sha, idx["capture_id"]):
            raise ValueError("Joint chunk belongs to a different recording")
        for f in payload["frames"]:
            frames[f["timestamp_us"]] = f.get("image_landmarks")
    recorded = sorted(frames)
    if not recorded:
        raise ValueError("No joint frames")
    meta = json.loads(subprocess.check_output(["ffprobe","-v","error","-select_streams","v:0","-show_frames","-show_streams",
        "-show_entries","frame=best_effort_timestamp:stream=width,height,time_base,duration:stream_side_data=rotation","-of","json",str(video)]))
    stream = meta["streams"][0]
    w,h = stream["width"],stream["height"]
    if any(int(d.get("rotation",0)) % 360 for d in stream.get("side_data_list",[])):
        raise ValueError("This experiment expects display-oriented pixels without rotation metadata")
    time_base = Fraction(stream["time_base"])
    if abs(float(stream["duration"])*1_000_000 - idx["duration_us"]) > 1_000:
        raise ValueError("Use an untrimmed joint recording on the same source clock")
    clock = [round(int(f["best_effort_timestamp"])*time_base*1_000_000) for f in meta["frames"]]
    opts = ObjectDetectorOptions(base_options=BaseOptions(model_asset_path=str(model)),score_threshold=.28,category_allowlist=["tennis racket"])
    decoder = ["ffmpeg","-v","error","-i",str(video),"-map","0:v:0","-fps_mode","passthrough","-f","rawvideo","-pix_fmt","rgb24","pipe:1"]
    matched = 0
    with NamedTemporaryFile("w",dir=output.parent,delete=False) as out:
        temp = Path(out.name)
        try:
            with ObjectDetector.create_from_options(opts) as detector, subprocess.Popen(decoder, stdout=subprocess.PIPE) as reader:
                try:
                    last_tick = -1
                    for n,t in enumerate(clock):
                        data = reader.stdout.read(w*h*3)
                        if len(data) != w*h*3:
                            raise ValueError("Incomplete decoded frame")
                        t -= clock[0]
                        tick = round(t * 30/1_000_000)
                        # Only publish the nearest source frame to each 30 Hz slot for this fixture.
                        if n+1 < len(clock) and abs(clock[n+1]-clock[0]-tick*1_000_000/30) < abs(t-tick*1_000_000/30):
                            continue
                        if tick == last_tick:
                            continue
                        last_tick = tick
                        j = bisect.bisect_left(recorded,t)
                        k = min(recorded[max(0,j-1):j+1], key=lambda x: abs(x-t))
                        region = hand_region(frames[k],w,h) if abs(k-t)<=2 else None
                        selected, wrist = None, None
                        if region:
                            matched += 1
                            x,y,size,wrists,torso = region
                            pixels = np.frombuffer(data,dtype=np.uint8).reshape(h,w,3)
                            crop = mp.Image(image_format=mp.ImageFormat.SRGB,data=pixels[y:y+size,x:x+size].copy())
                            boxes = []
                            for detection in detector.detect(crop).detections:
                                rect = detection.bounding_box
                                x0,y0=rect.origin_x,rect.origin_y
                                box = [x+max(0,x0),y+max(0,y0),x+min(size,x0+rect.width),y+min(size,y0+rect.height)]
                                if box[2]>box[0] and box[3]>box[1]:
                                    boxes.append(dict(box_px=box, score=detection.categories[0].score))
                            selected,wrist = choose_racket(boxes,wrists,torso)
                        out.write(json.dumps(dict(frame=n,pts_us=t,source_sha256=sha,width=w,height=h,
                            wrist=wrist,racket=selected))+"\n")
                    if reader.stdout.read(1) or reader.wait() != 0:
                        raise ValueError("Video frame count mismatch or decode failure")
                finally:
                    reader.stdout.close()
                    if reader.poll() is None:
                        reader.kill()
            if not matched:
                raise ValueError("No selected-athlete frames match decoded timestamps")
        except BaseException:
            temp.unlink(missing_ok=True)
            raise
    temp.replace(output)


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    for arg in ("video","recording","model","output"):
        parser.add_argument(arg,type=Path)
    run(**vars(parser.parse_args()))
