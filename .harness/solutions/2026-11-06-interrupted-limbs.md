---
problem: 3D 캐릭터 팔이나 다리가 갑자기 잘려 보임
module: app
symptoms: ["팔이 잘려져보여", "팔다리 끊김"]
root_cause: Each limb segment required two confident endpoints, so one weak elbow could detach a confidently observed wrist.
tags: [avatar, occlusion, playback]
date: 2026-11-06
---

0.6.1 could display an isolated wrist or ankle even when its neighbouring segment was absent.
The assisted viewer can now recover short, bracketed joint dropouts, connect an intermediate joint
to a supported endpoint and smoothly blend weaker estimates toward a body-relative guide. Its
geometry is explicitly visual. The strict view and analysis keep the original observations.

Use the bundled ten-second Lateral Squat Wave excerpt as a positive control; use partially
occluded captures or the dropped-joint regression fixtures to exercise recovery. The S25 Ultra
observed all 300 frames of the positive control. The twelve bilateral shoulder, elbow, wrist,
hip, knee and ankle landmarks met the display threshold on every frame. On a separate previously
stored 353-frame capture, the same 199 observed torso frames had at least one incomplete arm
chain on 127 frames in 0.6.1 and zero in the updated assisted view. This counts existence of
upper-arm and forearm segments, not ground-truth motion accuracy. Keep the two clips separate.
