# Larger original-video limit
승인: supervisor / 2026-11-05 (bounded 2 GiB scope approved before implementation)

## Goal / done
Raise original capture/import/upload maximum from512MiB to2GiB (2147483648bytes), consistently
across Android, API contract and database. Motion-duration changes are handled in a separate supervised workstream.

## Investigation / design
Android and Go stream bytes through bounded buffers and use64-bit lengths. The database has a
512MiB CHECK in migration0004, so add migration0005 rather than rewrite historical SQL.
Use fixed-size metadata-only tests for former/new boundary values; do not allocate multi-GB fixtures.
Rejected unlimited input: it removes the bounded collection contract. Rejected editing0004 alone:
already initialized databases would retain the old constraint. Rollback must reject incompatible
large records atomically without deleting recordings or metadata.

## Checkpoints
- [x] Kotlin/Go boundary tests RED then GREEN.
- [x] Shared caps/messages, recorder headroom and new DB migration.
- [x] Current contract/run/security documentation updated.
- [x] Combined Android unit tests/debug APK and supervisor gates/review (root after motion integration).

## Risk / proof limits
No actual2GiB file copy/record/upload or live database migration is implied by metadata tests/build.
Large uploads still use existing timeouts; server deployments must apply0005 before receiving
larger originals. A down migration fails if data exceeds the restored512MiB bound.

## Evidence
RED: Go `TestOriginalVideoSizeBoundary` rejected536870913/1073741824/2147483647/2147483648bytes
under the oldcap (exit1). Kotlin6test run had1 assertion-path failure in the new valid-size case
(IllegalArgumentException), not a compilation failure.
GREEN: `go test ./internal/capture ./cmd/api -count=1` exit0; `:core-capture:test` exit0,
`BUILD SUCCESSFUL in2s`. These are metadata/JSON boundary tests without giant file allocations.
`git diff --check` exit0. Live database migration and large-transfer runtime remain unverified.
Combined Android final unit tests and APK build passed (2026-11-05); supervisor independently
ran `check.sh` and `check-app.sh` successfully. Independent static security review found no P1.
