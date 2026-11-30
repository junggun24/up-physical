# Motion preview: fractional PTS cadence and camera identity

> Fact/Intent · 2026-11-05. These are code/test findings, not observed phone reconstruction results.

- At60FPS, integer PTS intervals can alternate16666/16667µs. Requiring a minimum16667µs
  unnecessarily drops ordinary frames. Use documented microsecond rounding tolerance/floor,
  preserve actual PTS and regress the rounded sequence. Do not synthesize timestamps.
- Changing a remembered recorder controller does not itself rerun an existing AndroidView
  factory. Key preview composition by controller identity so a selected new quality binds
  the new controller; same-controller scrolling still reattaches without interrupting capture.
- Source video owns approximate playback time. A failed MediaPlayer must be nulled/guarded
  before seek/play callbacks; retain manual avatar scrubbing when source playback fails.
- Local derived data is not automatically trustworthy. Bound reads before JSON parsing and
  validate source/model/preprocessing identity plus duration/frame-count limits.
- Native cleanup must run independently for image/bitmap/model/codec/extractor and preserve
  an original exception. Cancellation cannot publish an abandoned result over a previous valid one.
