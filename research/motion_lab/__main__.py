"""Local research CLI. All training is bounded; no network or paid service calls."""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path


def parser():
    p = argparse.ArgumentParser(description=__doc__)
    commands = p.add_subparsers(dest="command", required=True)
    d = commands.add_parser("doctor", help="probe actual device forward/backward")
    d.add_argument("--device", choices=["auto", "cpu", "mps", "cuda"], default="auto")
    t = commands.add_parser("train", help="random initialization, source-disjoint validation")
    t.add_argument("--train", type=Path, nargs="+", required=True)
    t.add_argument("--validation", type=Path, nargs="+", required=True)
    t.add_argument("--output", type=Path, required=True)
    t.add_argument("--device", choices=["auto", "cpu", "mps", "cuda"], default="auto")
    t.add_argument("--steps", type=int, default=100, help="total step target, including resumed steps")
    t.add_argument("--window", type=int, default=27)
    t.add_argument("--channels", type=int, default=64)
    t.add_argument("--blocks", type=int, default=3)
    t.add_argument("--seed", type=int, default=0)
    t.add_argument("--learning-rate", type=float, default=.001)
    t.add_argument("--dropout", type=float, default=.1)
    t.add_argument("--fixed-camera", action="store_true", help="diagnostic only; disable random camera augmentation")
    t.add_argument("--max-seconds", type=float, default=120, help="soft whole-run budget, checked between operations; checkpoint writes may overrun")
    t.add_argument("--resume", type=Path)
    e = commands.add_parser("evaluate", help="evaluate projected labels; rejects training sources")
    e.add_argument("--checkpoint", type=Path, required=True)
    e.add_argument("--sequences", type=Path, nargs="+", required=True)
    e.add_argument("--device", choices=["auto", "cpu", "mps", "cuda"], default="auto")
    e.add_argument("--max-seconds", type=float, default=120)
    c = commands.add_parser("import-cmu", help="convert local original ASF/AMC into explicit meter/PTS sequence")
    c.add_argument("--asf", type=Path, required=True)
    c.add_argument("--amc", type=Path, required=True)
    c.add_argument("--fps", type=float, required=True)
    c.add_argument("--source-id", required=True)
    c.add_argument("--subject-id", required=True)
    c.add_argument("--output", type=Path, required=True)
    c.add_argument("--license", required=True, dest="license_note")
    c.add_argument("--source-url", required=True)
    v = commands.add_parser("extract2d", help="local decoded video to image-space observations only")
    v.add_argument("--video", type=Path, required=True)
    v.add_argument("--model", type=Path, required=True, help="local MediaPipe PoseLandmarker .task asset")
    v.add_argument("--output", type=Path, required=True)
    v.add_argument("--start-seconds", type=float, default=0)
    v.add_argument("--duration-seconds", type=float, default=10)
    v.add_argument("--max-fps", type=float, default=30)
    v.add_argument("--max-side", type=int, default=960)
    v.add_argument("--min-confidence", type=float, default=.5)
    r = commands.add_parser("reconstruct", help="own TCN from image-space observations; estimated scale")
    r.add_argument("--observations", type=Path, required=True)
    r.add_argument("--checkpoint", type=Path, required=True)
    r.add_argument("--output", type=Path, required=True)
    r.add_argument("--device", choices=["auto", "cpu", "mps", "cuda"], default="auto")
    r.add_argument("--focal-px", type=float, help="upright source pixels; default assumes display height")
    r.add_argument("--batch-size", type=int, default=32)
    r.add_argument("--max-gap-us", type=int, default=250000)
    r.add_argument("--max-seconds", type=float, default=120)
    k = commands.add_parser("constrain", help="experimental 2D/bone fit; does not improve or replace the learned TCN")
    k.add_argument("--reconstruction", type=Path, required=True, help="raw own-TCN reconstruction, preserved unchanged")
    k.add_argument("--observations", type=Path, required=True)
    k.add_argument("--output", type=Path, required=True, help="new explicitly hybrid JSON")
    k.add_argument("--steps", type=int, default=600)
    k.add_argument("--max-seconds", type=float, default=60)
    b = commands.add_parser("build-player", help="package local original-video and inferred-character comparison")
    b.add_argument("--reconstruction", type=Path, required=True)
    b.add_argument("--observations", type=Path, required=True)
    b.add_argument("--video", type=Path, required=True)
    b.add_argument("--output", type=Path, required=True, help="new package directory")
    research_root = Path(__file__).resolve().parents[1]
    b.add_argument("--three-root", type=Path, default=research_root/"viewer"/"node_modules"/"three")
    b.add_argument("--athlete", type=Path, default=research_root/"data"/"assets"/"athlete.glb")
    s = commands.add_parser("serve-player", help="serve one player package on loopback with video byte ranges")
    s.add_argument("--directory", type=Path, required=True)
    s.add_argument("--port", type=int, default=8788)
    return p


def main(argv=None):
    args = parser().parse_args(argv)
    try:
        if args.command == "doctor":
            from .runtime import doctor
            result = doctor(args.device)
        elif args.command == "train":
            from .training import fit
            result = fit(args.train, args.validation, args.output, device=args.device, steps=args.steps,
                         window=args.window, channels=args.channels, blocks=args.blocks, seed=args.seed,
                         learning_rate=args.learning_rate, dropout=args.dropout,
                         random_camera=not args.fixed_camera, max_seconds=args.max_seconds, resume=args.resume)
        elif args.command == "evaluate":
            from .training import evaluate_checkpoint
            result = evaluate_checkpoint(args.checkpoint, args.sequences, device=args.device, max_seconds=args.max_seconds)
        elif args.command == "extract2d":
            from .video import extract_video_2d
            document = extract_video_2d(args.video, args.model, args.output, start_seconds=args.start_seconds,
                                       duration_seconds=args.duration_seconds, max_fps=args.max_fps,
                                       max_side=args.max_side, min_confidence=args.min_confidence)
            result = {"output": str(args.output), "source": document["source"], "range": document["range"],
                      "frames": len(document["frames"]),
                      "observed_frames": sum(f["status"] == "observed" for f in document["frames"]),
                      "coordinate_space": document["coordinate_space"]}
        elif args.command == "serve-player":
            from .server import serve_player
            serve_player(args.directory, port=args.port)
            return 0
        elif args.command == "build-player":
            from .player import build_player
            index = build_player(args.reconstruction, args.observations, args.video, args.output,
                                 three_root=args.three_root, athlete_path=args.athlete)
            result = {"index": str(index), "output": str(args.output),
                      "local_only": True, "note": "3D is inferred; display retargeting is not anatomical ground truth"}
        elif args.command == "reconstruct":
            from .inference import reconstruct
            document = reconstruct(args.observations, args.checkpoint, args.output, device=args.device,
                                   focal_px=args.focal_px, batch_size=args.batch_size,
                                   max_gap_us=args.max_gap_us, max_seconds=args.max_seconds)
            result = {"output": str(args.output), "summary": document["summary"],
                      "normalization": document["normalization"], "runtime": document["runtime"],
                      "limitations": document["limitations"]}
        elif args.command == "constrain":
            from .constraints import refine_reconstruction
            document = refine_reconstruction(args.reconstruction, args.observations, args.output,
                                             steps=args.steps, max_seconds=args.max_seconds)
            result = {"output": str(args.output), "reconstruction_method": document["reconstruction_method"],
                      "constraints": document["constraints"], "limitations": document["limitations"]}
        else:
            from .cmu import import_cmu
            from .data import save_sequence
            seq = import_cmu(args.asf, args.amc, source_id=args.source_id, subject_id=args.subject_id,
                             frame_rate=args.fps, source_url=args.source_url, rights_basis=args.license_note)
            if args.output.exists():
                raise ValueError("refusing to overwrite existing imported sequence")
            args.output.parent.mkdir(parents=True, exist_ok=True)
            save_sequence(seq, args.output)
            result = {"output": str(args.output), "source_id": seq.source_id,
                      "frames": len(seq.timestamps_us), "units": "meters", "provenance": seq.provenance}
        print(json.dumps(result, indent=2, allow_nan=False))
        return 0
    except (ValueError, RuntimeError, OSError, ImportError, KeyError) as error:
        print(f"motion-lab: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
