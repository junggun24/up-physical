# Selected person's outline changes during a swing

On an 11.799 s capture, the original 0.5.0 result contained 164 observed poses
in 353 samples. A nonpublishing Galaxy S25 Ultra replay verified the original
source SHA-256, reused the published target at 6.657714 s, and reproduced all
353 hit/miss decisions. Of 189 missing samples, 148 had no raw pose, one had
no eligible candidate, and 40 had candidates rejected by the matcher.

At 6.718 and 6.752 s the eligible outline height changed from 0.485 to 0.237
of the display height, while the torso center moved from (0.480, 0.523) to
(0.481, 0.520). The previous size gate rejected this observation. Use the
center and pixel diameter of both shoulders and hips in the matching cost.
Accept a candidate that fails outline checks only if torso continuity and
clothing appearance agree. Preserve rejection of ambiguous candidates.
Legacy selection descriptors acquire these torso measurements at the first
accepted match in each direction.

The updated 0.5.1 replay retained every old hit and connected 35 additional
observations (199/353). Without the torso descriptors, replaying the identical
candidate stream gave 164 again. During the 6.74–7.28 s window the matched
count increased from 3/16 to 16/16. Both versions rejected the overlapping
candidates at 2.139 s. At 0.5 and 1.5 s, low-threshold full-frame and cropped
image probes did not detect a pose. A 9.35 s low-threshold probe placed the
only eligible candidate's torso outside the left image boundary. There is no
independent ground-truth identity annotation for these sequences.

Reproduce on-device using the debug instrumentation's auditCapture argument.
It uses the published target and range, creates scratch files under private
cache, and compares output timestamps to the existing result without publishing.
Use spotCapture with spotProbe=sensitive for independent still-image probes.
Temporary selection-audit.jsonl contains candidate measurements and should be
removed after the local comparison. Never attach it or the source to server logs.
