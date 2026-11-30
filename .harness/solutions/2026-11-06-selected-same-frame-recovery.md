# Recover evidence from a brief selected-player dropout

The 9.35 s US Open serve fixture had 540 observed / 561 samples with selected
model v3. In its published range, the full-frame detector produced zero poses
at 3.850–3.883 s and the tracker rejected one foreshortened pose at 3.900 s.
At 9.067 s the detector produced overlapping estimates on the same player.
A single ambiguous frame put the tracker into its crossing guard for the rest
of the clip. The player is visible in the source in both intervals.

Selected model v4 compares the previous measured image joints with current
candidates when ordinary torso/appearance matching is tied. It requires enough
visible distal and upper-body measurements and a uniquely better match. Existing
ambiguous tracks cannot relock on a single person. In a short forward dropout,
a separate still-image detector can inspect current pixels in a padded region
around the last measured body. Map local normalized x/y/z back into the image,
retain the hip-relative world-space measurements, and apply the usual identity
constraints. An unresolved pair can be reconsidered on that frame only when
the boxes nearly coincide and a single independent crop observation agrees with
both measurements and the previous frame from head to ankles. A normal crossing
with conflicting limbs must remain ambiguous.

Model upgrades use a new analysis generation. Old results remain readable, and
old-model partial checkpoints do not contribute to the new measurement. Before
shipping, run the read-only auditCapture probe on both the US Open serve and the
11.8 s multi-person control. Compare observed timestamps and inspect identities.
The control's unresolved crossing at 2.139144 s should stay unselected.

**Galaxy regression evidence.** For this fixture the read-only v4 audit observed
561/561 selected poses, retaining all 540 prior observations and adding 21 on
the exact source timestamps. The independent image pass provided new
measurements at 3.850000, 3.866666 and 3.883333 s after zero primary detections,
and at 9.133333 and 9.200000 s after ambiguous pairs. Continuity connected
the remaining timestamps. Four former misses were independently checked against
manually marked broad torso regions. This checks player location; a manually
marked athlete ROI does not establish anatomical accuracy in depth.

A separate 10-timestamp wrist probe compared saved observations with independent
full-frame and focused still detections. Of 120 shoulder/elbow/wrist/hip/knee/ankle
joint observations, 106, 106 and 109 passed the probe's visibility cutoff.
Of 20 wrists, 12, 13 and 13 did. Three of those timestamps yielded neither
wrist with the focused detector. A selected body at every timestamp therefore
coexists with missing or uncertain individual joints. These sparse confidence
counts are neither a full-clip rate nor calibrated 3D positional error.

The published v4 serve generation was also checked at all 561 saved timestamps
on the S25 GPU. The default camera showed at least 1,534 changed pixels against
the empty studio at each timestamp. Complete head/trunk/arm/leg/hand/foot geometry
went from 512/561 in 0.9.0 to 561/561 in 0.10.0. Held reference frames went from
21 to zero; two brief inverted torso observations were corrected for playback
using neighbouring observations. All 12 major joints simultaneously in-frame
at confidence >=0.60 remained 226/561. As an independent crossing control,
the 11.8-second recording kept 199 prior detections, added one, and continued to
abstain on the two-person overlap at 2.139 seconds.
