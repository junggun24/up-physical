# Android 15+ foreground media processing startup

**Symptom.** The S25 reported “기기에서 백그라운드 분석을 시작할 수 없습니다” at the beginning of target analysis.

**Cause.** The packaged APK declares both service types (binary manifest value 0x2001) and the media processing permission. In the resolved Core 1.17.0 AAR, ServiceCompat.Api34Impl.startForeground masks positive service types with 1073745919 (0x40000fff). Applying this mask to the Android 15 mediaProcessing type (0x2000) produces type 0. The OS requires a type for this target SDK.

**Implementation.** On API 35 and later, pass mediaProcessing directly to the three-argument platform startForeground method. Earlier versions retain their established local-file-processing service type. Log the startup step and exception on further promotion failures.

**Local check.** ForegroundPromotionTest covers SDK 26, 28, 29, 34, 35 and 36. For a device check, start a selected clip from the app, go Home, inspect the running service type, then check notification delivery after the analysis completes.

**Device check.** On a Galaxy S25 Ultra (API 36), 0.4.0 reproduced the promotion failure after notification permission was granted. With 0.4.1, selecting candidate 1 for a six-second clip and going Home kept the service active with type 0x2000. Tapping the completion notification opened the saved avatar. Playback advanced to 1.30 s, with 350 of 358 frames reporting a tracked pose. The selection frame had one candidate, so this run did not exercise choosing between two visible candidates.
