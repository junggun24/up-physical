# Capture required-input guidance

> Fact/Intent · 2026-11-05. Supervisor approved a scoped capture-form feedback fix.

- Report: `이름·촬영 방향은 비어 있지 않은 짧은 한 줄로 입력해 주세요` while importing a video.
- Confirmed code cause of ambiguity: initial sport/movement are empty; a shared label validator
  emitted the same message for sport, movement, view, device manufacturer and device model.
  The user's exact field values were not inspected, so a particular missing field is unconfirmed.
- Regression reproduction: `CaptureInputValidationTest` initially ran with 2/2 assertion failures
  because invalid sport/device values did not identify their fields.
- Fix: share pure per-field preflight errors between UI/action guards, label required inputs with
  examples, show inline errors on attempted acquisition, and guard import before opening the picker.
  Repository/manifest validation names the exact field. No inferred labels or relaxed byte/control rules.
- UI and preflight trim label edges consistently with original repository normalization. Manifest
  validation still rejects untrimmed embedded controls and invalid device metadata.
- Verification: `:core-capture:test :app:testDebugUnitTest :app:assembleDebug` passed (exit0,
  `BUILD SUCCESSFUL`, 2026-11-05). New four regression tests and existing store/decoder tests pass.
  Physical-phone UI remains a separate check; this does not prove the user's actual field values.
