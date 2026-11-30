"""Estimate apparent face opening from manually measured rim spans in source pixels."""
import argparse
from bisect import bisect_left
import json
import math
from pathlib import Path


def apparent_roll(width_px, grip_to_head_px):
    # Ring centerline width, tube diameter and shaft-to-center length of the
    # generic visual asset (metres). A side-on frame retains the rim thickness.
    if width_px <= 0 or grip_to_head_px < 3:
        raise ValueError("Degenerate racket dimensions")
    apparent_width = width_px / grip_to_head_px * .446
    cosine = min(1., max(0., (apparent_width - .018) / .258))
    return math.degrees(math.acos(cosine))


def make_face_track(track, marks):
    if track["source_sha256"] != marks["source_sha256"]:
        raise ValueError("Mismatched racket and silhouette sources")
    rows = track["frames"]
    observations = {}
    for key, width in marks["marks"].items():
        idx = int(key)
        if not 0 <= idx < len(rows):
            raise ValueError("Invalid silhouette frame")
        r = rows[idx]
        if r["hand"] and r["status"] != "unknown":
            observations[idx] = apparent_roll(width, math.dist(r["gripPx"], r["headPx"]))
    indices = sorted(observations)
    frames = []
    for i, r in enumerate(rows):
        roll, status = None, "unmeasured"
        if i in observations:
            roll, status = observations[i], "rim-span"
        elif r["hand"]:
            j = bisect_left(indices, i)
            a = indices[j-1] if j else None
            b = indices[j] if j < len(indices) else None
            def connected(k):
                if k is None or abs(rows[k]["t"] - r["t"]) > 50_001:
                    return False
                return all(f["hand"] == r["hand"] for f in rows[min(k,i):max(k,i)+1])
            if connected(a) and connected(b):
                frac = (r["t"]-rows[a]["t"])/(rows[b]["t"]-rows[a]["t"])
                roll = (1-frac)*observations[a]+frac*observations[b]
                status = "interpolated"
            elif connected(a) or connected(b):
                k = a if connected(a) else b
                # Ease to the display default at the measured window boundary.
                roll = observations[k] * max(0, 1-abs(r["t"]-rows[k]["t"])/50_000)
                status = "display-transition"
        frames.append(dict(t=r["t"], rollDeg=roll, status=status))
    return dict(source_sha256=track["source_sha256"], frames=frames,
        method="Apparent rim width, shaft assumed in image plane. Unsigned roll, one display convention; face normal and depth are unobserved.")


if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    for k in ("track","marks","output"):
        parser.add_argument(k,type=Path)
    args=parser.parse_args()
    result=make_face_track(json.loads(args.track.read_text()),json.loads(args.marks.read_text()))
    args.output.write_text(json.dumps(result,allow_nan=False)+"\n")
