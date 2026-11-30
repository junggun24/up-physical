# Removing the 30-second preview gate safely

> Fact/Intent · 2026-11-05. User requested2GiB originals and no fixed video-duration limit.

The old extractor accumulated every frame into one MotionPreview and accepted only30s. Removing
that guard alone would cause frame memory and whole-result JSON parsing to grow with clip length.
The new extractor flushes600-frame chunks while preserving continuous actual decoder PTS/model
tracking. An immutable generation directory and small atomic pointer publish only completed data.
Playback loads a two-chunk core timeline through one conflated IO collector; no JSON read is done
on a UI playback tick. The index still grows with recording length and both index/chunk JSON reads
are byte-bounded. This is no claim of unlimited storage, processing time or device media support.

Prepared-resource assignment belongs inside the worker withContext block. Assigning its return
outside can lose ownership if cancellation occurs during dispatch back to Main. Cancellation and
failure discard only unpublished work on noncancellable IO; current and previous completed results
remain. A late discard cannot remove an already-published generation. Legacy single JSON remains
readable only with matching original/model provenance. Source hashing checks cancellation too.

Regression checks cover90s/hour duration math, overflow, publish/failure/discard preservation,
path traversal, sparse oversized index rejection,600-frame bounds and generation pruning.
App tests+APK passed2026-11-05; actual phone long-video inference remains unverified.
