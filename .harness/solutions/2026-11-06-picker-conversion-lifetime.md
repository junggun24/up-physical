# Person picker conversion lifetime

A frame request first tries the original. Unsupported containers fall back to a local
MP4 remux and then to an SDR transcode when needed. A picker session keeps one usable
output open across timestamp changes. The conversion coroutine belongs to the picker
session; cancelling a superseded timestamp only stops that frame request. If a remux
cannot be decoded, release it before starting the more expensive SDR conversion.

Use the existing private conversion directory. Every temporary allocation runs the
process-once interrupted-file sweep before creating its file. A later service start
therefore cannot sweep an output currently leased by the picker in the same process.
The capture ViewModel keeps the session through activity rotation and the round trip
between playback and person selection. Confirming the target, dismissing the workflow,
or clearing the ViewModel cancels the conversion. Native readers finish before the file
is unlinked. Process death leaves the usual next-process sweep. The analysis service has a
separate decode lifecycle and can prepare its own conversion.

Run `:app:testDebugUnitTest --tests '*PreviewSourceCacheTest'` from the Android build.
Coverage includes multiple seeks, cancellation during a conversion or format transition,
fallback order and cleanup when a reader is still using the temporary output.
