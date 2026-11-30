"""Verify the delivered glTF's animation against the exact render payloads, including hidden intervals."""
import argparse
import json
import struct
from pathlib import Path

import numpy as np


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("animation", "grounded", "ground", "racket", "face"):
        parser.add_argument("--" + key, required=True, type=Path)
    args = parser.parse_args()
    blob = args.animation.read_bytes()
    magic, version, total, json_size, kind = struct.unpack_from("<4sIIII", blob)
    assert (magic, version, total, kind) == (b"glTF", 2, len(blob), 0x4E4F534A)
    gltf = json.loads(blob[20:20 + json_size])
    buf = blob[28 + json_size:]

    def accessor(i):
        a = gltf["accessors"][i]
        view = gltf["bufferViews"][a["bufferView"]]
        assert a["componentType"] == 5126 and "byteStride" not in view
        width = {"VEC3": 3, "VEC4": 4, "SCALAR": 1}[a["type"]]
        offset = view.get("byteOffset", 0) + a.get("byteOffset", 0)
        return np.frombuffer(buf, "<f4", a["count"] * width, offset).reshape(-1, width)

    def correspond(frames, time):
        matches = [f for f in frames if abs(f["t"] - time) <= 1]
        assert len(matches) == 1, time
        return matches[0]

    def rotation(quaternion):
        x, y, z, w = quaternion
        return np.array([
            [1 - 2*(y*y + z*z), 2*(x*y-z*w), 2*(x*z+y*w)],
            [2*(x*y+z*w), 1-2*(x*x+z*z), 2*(y*z-x*w)],
            [2*(x*z-y*w), 2*(y*z+x*w), 1-2*(x*x+y*y)]])

    poses = json.loads(args.grounded.read_bytes())
    ground = json.loads(args.ground.read_bytes())
    rack = json.loads(args.racket.read_bytes())["frames"]
    faces = json.loads(args.face.read_bytes())["frames"]
    clips = gltf["animations"]; assert len(clips) == 1
    clip = clips[0]
    tracks = {}
    nodes = gltf["nodes"]
    names = {n.get("name"):i for i,n in enumerate(nodes)}
    for n in ("CourtReferenceGrid", "EstimatedSupportAnchor", "StringBed", "Grip", "CarbonHoop", "Yoke"):
        assert n in names, n
    np.testing.assert_allclose(nodes[names["CourtReferenceGrid"]]["translation"][1], ground["ground_y_m"])
    parents = {nodes[child].get("name"): n.get("name") for n in nodes for child in n.get("children",[])}
    for channel in clip["channels"]:
        target = channel["target"]
        name = nodes[target["node"]]["name"]
        sampler = clip["samplers"][channel["sampler"]]
        times = accessor(sampler["input"])[:,0]
        np.testing.assert_allclose(times[:len(poses)], [p["t"]/1e6 for p in poses], rtol=0, atol=1e-6)
        if target["path"] == "scale":
            assert sampler.get("interpolation") == "STEP", name
        tracks[name,target["path"]] = accessor(sampler["output"])
    seen = hidden = roll_frames = supports = 0
    max_grip_error = 0.
    for i,(pose,support) in enumerate(zip(poses,ground["frames"],strict=True)):
        t = pose["t"]
        assert t == support["t"]
        r = correspond(rack, t); face = correspond(faces, t)
        joints = {n: np.array(values).reshape(4,4).T for n,values in pose["rig"].items()}
        for n,mat in joints.items():
            np.testing.assert_allclose(tracks[n,"translation"][i],mat[:3,3],rtol=0,atol=2e-6)
            np.testing.assert_allclose(rotation(tracks[n,"rotation"][i]),mat[:3,:3],rtol=0,atol=2e-5)
        anchor_scale = tracks["EstimatedSupportAnchor","scale"][i]
        np.testing.assert_array_equal(anchor_scale, np.full(3, int(bool(support["support"]))))
        if support["support"]:
            supports+=1
            np.testing.assert_allclose(tracks["EstimatedSupportAnchor","translation"][i],
                [support["anchor_xyz_m"][0],ground["ground_y_m"]+.002,support["anchor_xyz_m"][2]],atol=2e-6)
        active = r["status"] != "unknown"
        np.testing.assert_array_equal(tracks["ServeRacket","scale"][i],np.full(3,int(active)))
        if not active:
            hidden+=1;continue
        seen+=1
        h = r["hand"]
        palm = np.array([-.0046 if h=="RightHand" else .0046,-.0311,.0510,1.])
        while h in joints:
            palm = joints[h] @ palm
            h = parents.get(h)
        shaft = np.array(r["axis"]); shaft /= np.linalg.norm(shaft)
        rot = rotation(tracks["ServeRacket","rotation"][i])
        np.testing.assert_allclose(rot[:,1],shaft,atol=2e-6)
        grip = tracks["ServeRacket","translation"][i] + rot[:,1]*(r["attachmentFromButtM"]-.070)
        max_grip_error = max(max_grip_error, np.linalg.norm(grip-palm[:3]))
        roll = face["rollDeg"]
        if roll is not None: roll_frames+=1
        np.testing.assert_allclose(rot[2,2],np.cos(np.deg2rad(roll or 0.)),atol=2e-6)
    assert max_grip_error<2e-5, max_grip_error
    print(f"Validated {len(poses)} poses. Racket shown {seen}, hidden {hidden}, "
          f"unsigned-roll estimates {roll_frames}, support markers {supports}. "
          f"Maximum digital palm anchoring error {max_grip_error:.3g} m.")


if __name__ == "__main__":
    main()
