# 재생할 때 글씨가 계속 바뀌면서 화면이 흔들림

MotionPreviewViewer used to put frame-specific pose explanations between the
OpenGL surface and the playback controls. A short rotation hint could become
several wrapped sentences about interpolation, individual joints and estimated
or neutral limbs on the next frame. The original-video controls and slider then
moved vertically inside the scroll column. The tenths display also changed
during playback, and seek feedback alternated as the renderer caught up.

Keep the avatar, time readout, slider and play/pause controls ahead of
variable-height diagnostic and equipment content. During playback and dragging,
show one steady message for the interaction; show the actual source-frame
diagnostics on pause. Keep tenths for inspection and use whole seconds and
tabular digits while playing. Raw pose measurements and renderer timing are
independent of this presentation policy.

PlaybackReadoutTest covers alternating display states and precision. With the
debug and instrumentation APKs installed, run
`am instrument -w -e playbackLayout virtual com.upphysical.app.test/com.upphysical.app.pose.HdrFixtureInstrumentation`.
This renders the actual viewer at 300dp on a separate, private Android display
with a synthetic source alternating measured and held poses. It checks that
the slider keeps its pixel bounds, the clock advances, and frame-specific
feedback resumes on pause. Use `playbackLayout=true` to run the same checks
in the foreground Activity on an available, unlocked test device.

S25 Ultra foreground check showed a single slider and avatar rectangle for 20
samples at the ordinary screen width. The independently width-verified 300dp
run kept the avatar at (56,390)–(788,1290) and the slider at
(28,1399)–(816,1523) pixels for the same 20 samples, including transitions
between measured and held frames, and restored frame feedback on pause.
