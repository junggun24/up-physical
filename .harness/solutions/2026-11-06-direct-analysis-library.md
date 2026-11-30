# Whole-video analysis and saved results

An ordinary library open should publish the local pose timeline before the original is
validated for comparison. Keep video reads, model execution and the equipment sidecar
independent. Match the sidecar to the motion generation, original fingerprint and range.
When the user has started scrubbing or playing, an automatic equipment search must not
move the cursor. A duplicate import needs an unambiguous full-video result and a content
match; path or file name alone cannot establish either.

Galaxy regression probes in HdrFixtureInstrumentation:

- `directIntake=true` supplies a fresh 10-second clip through the picker callback. Expect
  automatic single-person selection, full duration, one catalog entry and one service run
  after selecting the file twice.
- `autoTennisCapture=<id>` reports candidate timestamps, cache time and still decode time
  separately. The US Open serve fixture brackets 3.500000 to 3.516666 seconds without a
  user-supplied playback cursor. Run again in a fresh process to exercise persisted results.
- `libraryDeleteProbe=true` creates its own UUID. It removes a restored result independently,
  then removes the local capture, motion and private original. Use only generated fixtures to
  exercise the destructive confirmation on a real device.
