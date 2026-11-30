# Weak wrists despite selecting the correct athlete

The 9.35-second US Open serve has 561 saved analysis timestamps. In the selected-v4
result the athlete was tracked at all 561, but only 226 qualified for all 12 major
landmarks. Of the 335 failures, 293 included a wrist and 90 had no other failing
joint. All 186 left-wrist and 233 right-wrist failures had low visibility confidence;
their predicted image locations remained in bounds. The right wrist stayed below
0.60 at every timestamp from 6.383333 through 9.333333 seconds. Rear-view frames
at 7.017 and 7.467 s show the arms overlapping the torso, making an independent
wrist mark difficult. Some low-confidence wrists in other frames are clearly
visible and the model can already be close to their actual image location.

Run the paired wrist fixture on the same source hash, anchor, range and ordered
timestamps. Compare wrist, elbow and all-12 gains/losses, and verify existing
strong coordinates and selected torsos did not change. Compare representative
wrist coordinates to markings made on the original image before inspecting the
new result. Frames where the wrist is concealed do not establish positional error.
Keep source-joint confidence and image-bound criteria fixed at 0.60 for all runs.

On the S25 Ultra the selected-v5 same-frame, higher-resolution player crop raised
all-12 observations from 226 to 236 of 561, left/right wrists from 375/328 to
379/331 and elbows from 441/433 to 452/442. No previously qualifying joint was
lost or moved. The improvement was concentrated around 5 s (6 additional all-12
frames in that second). Both wrists still failed the visibility threshold in
every frame from 7.0 up to 8.0 s. Of the seven new wrist observations, three
left wrists at 5.700–5.733 s were identifiable on the source and within 12 pixels
of the manual mark both before and after refinement. The other four were
visually ambiguous. This measures coverage; it does not establish lower 3D error.
A second upper-body crop added only one visually uncertain right wrist and no
additional all-12 frames on this source. It was left out of the released path.

The final local result was reopened on the S25 Ultra and compared to the
candidate at each of 561 timestamps, including image landmarks. Device playback
rendered a complete avatar at all 561 timestamps; the source coverage panel
reported 236/561 with all 12 visible. The automatic racket/ball review found
the same contact bracket at 3.500000–3.516666 s. Repeat full extractions during
the paired device checks took 195 and 400 seconds respectively.

## Independent wrist observations during a two-handed grip or return

The v5 full-body and player-crop passes both required a visible elbow before
accepting a wrist. On the 180-frame two-handed backhand, 80 of 97 missing right
wrists coincided with a weak right elbow. On the 180-frame Sharapova return, this
was true for 136 of 145 missing right wrists in frames with a selected person.
Source inspection showed both hidden far-side arms and visible wrists extending
beyond an obscured elbow. A diagnostic host run on 58 selected weak return
frames found 12 qualifying right wrists from a Heavy person crop. Eleven had
a weak elbow. For the seven of these wrists with an independent image label,
the Heavy projection was within 5.1 source pixels and closer to the right hand.

Selected-v6 retains good primary joints. If a wrist is still weak after v5
refinement, an independent Heavy crop can supply its same-frame image point and
shoulder-relative 3D offset. The detached-hand path requires corroborating
visible finger landmarks, the separately observed other hand, compatible
shoulder axes and matching torso/subject. It leaves the elbow's weak evidence
untouched. A coincident pair of wrist detections cannot supply the new wrist.

Matched S25 Ultra results at the unchanged 0.60 source-visibility threshold:

| Clip (180 timestamps each) | Right wrist v5 to v6 | All 12 v5 to v6 | Full fixture time v5 to v6 |
| --- | --- | --- | --- |
| Reves dos manos con pelota, original 0–6 s | 83 to 88 | 57 to 62 | 58.8 s to 254.3 s |
| Maria Sharapova on Amelia Island, original 12–18 s | 34 to 59 | 27 to 29 | 78.7 s to 177.0 s |

Both runs used identical source hashes, selected-person anchors and presentation
timestamps. These elapsed values are individual probe runs, not a controlled
device performance benchmark. Source observations and their projected accuracy
can be checked on the original; monocular depth has no ground truth here.
