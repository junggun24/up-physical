"""Score held-out original grip/head points only after the JVM sampling run has finished."""
import argparse
import csv
import json
import math
from pathlib import Path

import numpy as np


def ground_truth(labels, observations):
    annotated = [(split, mark) for split in ("anchors", "holdouts") for mark in labels[split]
                 if mark.get("clarity") in ("partial", "clear") and mark.get("gripPx") and mark.get("headPx")]
    annotated.sort(key=lambda entry: entry[1]["frame"])
    measured = [item.get("observation") for item in observations]
    measured = [p if p and not p.get("interpolated") else None for p in measured]
    assert len({v["frame"] for _, v in annotated}) == len(annotated)
    result = {}
    for i, (split, mark) in enumerate(annotated):
        n = mark["frame"]
        speed = []
        for k in (i-1, i+1):
            if not 0 <= k < len(annotated):
                continue
            other = annotated[k][1]
            j = other["frame"]
            if other["hand"] == mark["hand"] and 0 < abs(j-n) <= 12:
                dt = abs(observations[n]["positionUs"] - observations[j]["positionUs"]) / 1e6
                speed.append(math.dist(mark["headPx"], other["headPx"])/dt)
        velocity = np.mean(speed) if speed else None
        center = measured[n]
        stable = center is not None and 0 < n < len(measured)-1 and all(
            measured[j] is not None and measured[j]["wristIndex"] == center["wristIndex"] for j in (n-1,n+1))
        result[n] = dict(split=split, clarity=mark["clarity"], time_us=observations[n]["positionUs"],
                         source_hand=mark["hand"], expected_hand=16 if mark["hand"]=="RightHand" else 15,
                         grip=mark["gripPx"], head=mark["headPx"], direct=center is not None, stable=stable,
                         speed_px_s=velocity, speed=("unknown" if velocity is None else
                                                     ("fast" if velocity >= labels["width"] else "slow")))
    return result


def point_errors(obs, truth):
    if not obs:
        return dict(returned=False, success=False, correct_hand=False, grip_error=None, head_error=None, angle_error=None)
    g, h = np.array(obs["grip"]), np.array(obs["head"])
    axis, target = h-g, np.array(truth["head"])-truth["grip"]
    denom = np.linalg.norm(axis) * np.linalg.norm(target)
    angle = math.degrees(math.acos(np.clip(np.dot(axis,target)/denom,-1,1))) if denom > 1e-8 else None
    grip_error = math.dist(g, truth["grip"])
    head_error = math.dist(h, truth["head"])
    correct_hand = obs["hand"] == truth["expected_hand"]
    return dict(returned=True, success=correct_hand and max(grip_error,head_error)<=15, correct_hand=correct_hand,
                grip_error=grip_error, head_error=head_error, angle_error=angle)


def summarize(rows):
    def percentile(key, q):
        values = [r[key] for r in rows if r[key] is not None]
        return float(np.percentile(values,q)) if values else None
    n = len(rows)
    returned = sum(r["returned"] for r in rows)
    return dict(n=n, returned=returned, rejected=n-returned, success=sum(r["success"] for r in rows),
                wrong_hand=sum(r["returned"] and not r["correct_hand"] for r in rows),
                grip_median_px=percentile("grip_error",50), head_median_px=percentile("head_error",50),
                head_p90_px=percentile("head_error",90), angle_median_deg=percentile("angle_error",50))


def score(labels_file, s25_file, prediction_file, result_dir):
    labels = json.loads(labels_file.read_text())
    header, *obs = map(json.loads, s25_file.read_text().splitlines())
    assert labels["source_sha256"] == header["source_sha256"]
    truth = ground_truth(labels, obs)
    trials = []
    for row in csv.DictReader(prediction_file.read_text().splitlines(), delimiter="\t"):
        frame = int(row["frame"])
        mark = truth[frame]
        point = None
        if row["hand"]:
            point = dict(hand=int(row["hand"]), grip=[float(row["gripX"])*header["width"],float(row["gripY"])*header["height"]],
                         head=[float(row["headX"])*header["width"],float(row["headY"])*header["height"]])
        live = row["viewerLive"] == "true"
        reliable = row["viewerNotInferred"] == "true"
        # Preserve estimates for audit. Score only what the corresponding app would show.
        trial = dict(frame=frame, width=int(row["duration"]), guard=int(row["guard"]),
                     hands=row["handsMasked"]=="true", algorithm=row["algorithm"],
                     mode=row["mode"], point=point, viewer_live=live, viewer_not_inferred=reliable,
                     removed=int(row["directRemoved"]), left_us=int(row["leftGapUs"]),right_us=int(row["rightGapUs"]),
                     **mark, **point_errors(point if row["shown"] == "true" else None,mark))
        trials.append(trial)
    pairs = {(r["frame"], r["width"], r["guard"], r["hands"],r["algorithm"]):r for r in trials}
    for row in trials:
        partner = pairs[(row["frame"],row["width"],row["guard"],row["hands"],"after" if row["algorithm"]=="before" else "before")]
        row["common"] = row["returned"] and partner["returned"]
        row["exclusive"] = row["returned"] and not partner["returned"]
    groups = []
    for width in (0,1,3,5,9,15):
        for guard in (0,10):
            for hands in (False,True):
                for algorithm in ("before","after"):
                    pool = [r for r in trials if (r["width"],r["guard"],r["hands"],r["algorithm"]) == (width,guard,hands,algorithm)]
                    for key, sub in (("all",pool),("center_direct",[v for v in pool if v["direct"]]),
                                     ("continuous",[v for v in pool if v["stable"]]),
                                     ("naturally_missing",[v for v in pool if not v["direct"]]),
                                     ("fast",[v for v in pool if v["speed"]=="fast"]),
                                     ("slow",[v for v in pool if v["speed"]=="slow"]),
                                     ("original_holdout",[v for v in pool if v["split"]=="holdouts"]),
                                     ("both_returned",[v for v in pool if v["common"]]),
                                     ("only_here",[v for v in pool if v["exclusive"]])):
                        groups.append(dict(width=width, guard=guard, hands=hands,algorithm=algorithm,group=key,**summarize(sub)))
    def write_csv(filename,rows):
        with filename.open("w", newline="") as fp:
            writer = csv.DictWriter(fp,fieldnames=list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)
    result_dir.mkdir(exist_ok=True,parents=True)
    write_csv(result_dir/"trial-scores.csv",trials)
    write_csv(result_dir/"mask-summary.csv",groups)
    (result_dir/"scored.json").write_text(json.dumps(trials, ensure_ascii=False, allow_nan=False))
    return trials,groups


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    for arg in ("labels", "s25", "predictions", "output"):
        cli.add_argument(arg,type=Path)
    args = cli.parse_args()
    score(args.labels,args.s25,args.predictions,args.output)
