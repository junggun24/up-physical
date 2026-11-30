---
problem: 다리가 안 보이고 아바타가 짧게 끊김
module: app
symptoms: ["신뢰도가 낮은 관절은 숨겼어요.", "다리가 안 보임", "3D 모델이 끊김"]
root_cause: Lower-body visibility fell below the render threshold and a missing observation cleared the entire mannequin.
tags: [pose, leg, playback, visibility, interpolation]
date: 2026-11-06
---

The saved 11.799 s selection had 199 detected poses in 353 samples. Near 6.6 s the image coordinates
of both knees and ankles were inside the frame. Left/right confidence was 0.043/0.235 for the knees
and 0.094/0.396 for the ankles, below the observed renderer's 0.6 cutoff. Seven independent IMAGE-mode
probes of the same subject region on the phone showed mixed results when cropped, so the extraction
path was left alone. In-frame estimates are not ground truth.

The assisted viewer distinguishes low-confidence, in-image leg estimates from neutral leg geometry.
Observed-only mode remains available. Four interior outages around 4.1–4.6 s passed the short-gap
endpoint continuity test. The outages around 8.8 and 9.0 s failed the position/scale checks. On the
Galaxy, 403 rather than 385 of 708 fixed 60 Hz display samples contained a visible avatar. All 18
added samples were explicitly marked as interpolated; neither output changes the stored 199 count.
The blank ends are unbracketed. A paused viewer can jump to the next measured pose within ten seconds.

Use renderCapture for the on-device ES2 replay and legProbe for the optional paired crop experiment.
The probe prints four visibility percentages (left/right knee, left/right ankle), first for the original
image and then the crop; it does not export images or modify saved motion.
