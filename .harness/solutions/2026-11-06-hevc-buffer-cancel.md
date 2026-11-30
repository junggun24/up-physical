# S25 Ultra HEVC input buffer request cancelled

**Observed in 0.3.0.** During local 3D creation, the S25 Ultra reported
`Pending dequeue input buffer request cancelled`. The HEVC codec reported
`sendOutputBuffers: tried 5 realloc and failed` immediately before this error.
The active application displayed the error. Device logs did not identify a root cause
for the vendor's repeated buffer allocation failure.

**Application boundary.** The original loop recognized Android's CodecException and
the application's FrameAccessException. A plain IllegalStateException from the platform
buffer call could therefore escape the decoder fallback. Keep error translation local
to codec calls. Model, validation, publication and cancellation exceptions have their own
meaning and must not trigger a conversion.

**Device retry on 0.3.1.** The same 198.625-second, 1920×1080 HEVC source reported
a stopped decoder at dequeueOutputBuffer in this run. The new on-device SDR conversion
started and its progress appeared in the UI. Both input and output dequeue calls can
surface the aborted codec state. Regression tests also cover real cancellation propagation
and preservation of the primary exception when buffer release fails.

The full source reached at least 49% pose inference after successful conversion, then the
existing single-person validation rejected a multi-person observation. Separate runs on
0–8 s and 0–2 s also reached the multi-person rejection after conversion. No completed avatar
for this capture was verified. These device runs establish recovery from the codec failure;
they do not establish the number of people actually in the frame or tracker accuracy.
