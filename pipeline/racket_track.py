"""Build an annotation-assisted racket track with decoded video PTS. Requires ffprobe."""
import argparse
import hashlib
import json
import math
import subprocess
from bisect import bisect_left
from fractions import Fraction
from pathlib import Path


def axis(grip, head):
    dx, dy = head[0] - grip[0], grip[1] - head[1]
    length = math.hypot(dx, dy)
    if length < 3:
        return None
    return [dx / length, dy / length, 0.0]


def make_track(pts, anchors, width, height, max_gap_us=205_000, max_turn_degrees=105):
    if not pts or any(b <= a for a, b in zip(pts, pts[1:])):
        raise ValueError('Video PTS must strictly increase')
    indexed = {}
    for mark in anchors:
        n = mark['frame']
        if not isinstance(n, int) or not 0 <= n < len(pts) or n in indexed:
            raise ValueError('Anchor frame index invalid or duplicated')
        if 'reason' not in mark:
            if mark['hand'] not in ('RightHand', 'LeftHand'):
                raise ValueError('Invalid racket hand')
            for key in ('gripPx', 'headPx'):
                x, y = mark[key]
                if not (0 <= x < width and 0 <= y < height):
                    raise ValueError('Annotation outside source')
        indexed[n] = mark

    indices = sorted(indexed)
    result = []
    cos_limit = math.cos(math.radians(max_turn_degrees))
    for n, time in enumerate(pts):
        row = dict(t=time, hand=None, axis=None, faceNormal=None, status='unknown',
                   gripPx=None, headPx=None, confidence='unknown', grasp=None, attachmentFromButtM=None)
        pos = bisect_left(indices, n)
        if n in indexed:
            mark = indexed[n]
            if 'reason' not in mark:
                direction = axis(mark['gripPx'], mark['headPx'])
                if direction:
                    row.update(hand=mark['hand'], axis=direction, status='observed', grasp=mark.get('grasp', 'grip'),
                               gripPx=mark['gripPx'], headPx=mark['headPx'], confidence=mark['clarity'])
        elif 0 < pos < len(indices):
            left, right = indices[pos - 1], indices[pos]
            a, b = indexed[left], indexed[right]
            gap = pts[right] - pts[left]
            if (gap <= max_gap_us and 'reason' not in a and 'reason' not in b and a['hand'] == b['hand']
                    and a.get('grasp','grip') == b.get('grasp','grip')):
                first, last = (axis(r['gripPx'], r['headPx']) for r in (a, b))
                if first and last and sum(i*j for i, j in zip(first, last)) >= cos_limit:
                    weight = (time - pts[left]) / gap
                    points = [[(1-weight)*i + weight*j for i, j in zip(a[k], b[k])] for k in ('gripPx', 'headPx')]
                    direction = axis(*points)
                    if direction:
                        row.update(hand=a['hand'], axis=direction, status='interpolated', confidence='estimated', grasp=a.get('grasp','grip'),
                                   gripPx=points[0], headPx=points[1])
        if row['grasp']:
            row['attachmentFromButtM'] = 0.27 if row['grasp'] == 'throat' else 0.075
        result.append(row)
    return result


def timeline(video):
    probe = subprocess.check_output([
        'ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_frames', '-show_streams',
        '-show_entries', 'stream=width,height,time_base:frame=best_effort_timestamp', '-of', 'json', str(video)])
    info = json.loads(probe)
    stream = info['streams'][0]
    base = Fraction(stream['time_base'])
    pts = [round(int(f['best_effort_timestamp']) * base * 1_000_000) for f in info['frames']]
    return stream['width'], stream['height'], pts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('video', type=Path)
    parser.add_argument('annotations', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    source = json.loads(args.annotations.read_text())
    with args.video.open('rb') as f:
        digest = hashlib.file_digest(f, 'sha256').hexdigest()
    w, h, pts = timeline(args.video)
    if (digest, w, h) != (source['source_sha256'], source['width'], source['height']):
        raise ValueError('Video source or dimensions do not match annotations')
    frames = make_track(pts, source['anchors'], w, h)
    document = dict(source_sha256=digest, width=w, height=h, conventions={
        'axis': 'unit vector from manually marked grip to string-bed center on the image plane: +X right, +Y up; Z=0 is a rendering assumption',
        'attachment': 'gripPx is the visible grasp center, including left-hand throat carrying. Attach that point to the illustrated palm.',
        'faceNormal': 'unknown, racket face roll/depth unmeasured',
        'status': 'observed = manual image annotation; interpolated = PTS-linear between same-hand anchors <=205 ms and <=105 degrees; unknown = hide',
        'confidence': 'clear/partial are qualitative judgements, estimated is interpolation',
        'dimensions': 'illustrative adult racket, butt to tip 0.685 m, annotation axis from hand to string-bed center; no per-player length measurement',
    }, frames=frames)
    args.output.write_text(json.dumps(document, separators=(',', ':'), allow_nan=False) + '\n')


if __name__ == '__main__':
    main()
