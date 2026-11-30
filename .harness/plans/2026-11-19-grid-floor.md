# Fixed virtual grid floor

What: Add a thin, translucent world-space grid under the 3D model in both Filament athlete and legacy mannequin views. Why: provide a horizontal depth reference while retaining raised feet and jumps.

승인(기술): eng-review CONDITIONAL 2026-11-19, root + independent QA. The floor is a display convention fixed at Y=-0.945 m, approximately 2 mm below the authored athlete bind sole (-0.942998 m). It is not a camera/world ground estimate. The former legacy stage at -1.12 m would leave the rest athlete visibly floating 17.7 cm above it.

- Freeze runtime source contents and hashes under `.harness/tmp/grid-floor-20261119/baseline/` before edits.
- Reuse the existing Filament GLB loader with a small procedurally generated unlit line-only GLB. Share pure grid geometry/constants with the existing legacy STAGE mesh. No dependency or external asset download. Fixed 25 cm minor cells / 1 m major lines / 6 m extent. Depth testing ON, depth writing OFF, translucent lines, no opaque plate. Scene adds the grid independently of body detection and destroys its asset exactly once on teardown.
- Meaningful RED→GREEN geometry/material invariants: fixed flat Y, world spacing, non-degenerate upward triangles, no solid plate, consistent GLB positions; actual motion/rig remains unchanged. Synthetic raised-foot and lifted-root clearances must survive because no pose/rig/root/landing writes are introduced.
- Prove all 435 selected recording PTS rig matrices bitwise equal to frozen v7, plus synthetic jump/one-foot raised/root-lift. Reuse production-path exporter; do not claim hip-relative coordinates recover actual jump height.
- Root performs actual GPU grid contrast/depth occlusion, orbit and lifecycle verification. Run check-app, app tests and both APK builds; root owns ADB and Go gate. No commits/push, training, network or data mutation.

Rejected alternatives: foot-clamping/ground IK changes motion and violates raised-foot requirement; per-frame minimum-foot floor makes the grid move with the athlete; a CSS/screen overlay loses world-space perspective and body occlusion; an opaque plane can hide uncertain below-floor observations.

Rollback: remove the independent grid asset/draw call and restore legacy STAGE; all v7 motion source and stored data remain unchanged.

Implementation/host gates: shared grid is implemented in both production renderers; 309 tests and check-app passed, both APKs built. Independent host QA confirms all 435 actual PTS and three synthetic full exports bitwise equal before/after. The bounded device fixture includes 11 PNG states (including legacy shader draw, zoom/reset and scene reopen). Actual phone GPU visual acceptance remains pending root. See the solution for preserved RED failures, source/UI preservation and measured limits.

Device gate currently pending an ADB reconnection: installed-APK backup was interrupted and explicitly remains unverified; no installation was attempted. Host PASS is separate from phone GPU acceptance.

Device follow-up: independent PNG review rejected the first reopened-standing capture (body absent despite pose-derived CSV). The test capture protocol now drains the initial empty presentation, completes two requested presentation events, and asserts actual controlled foreground presence before accepting PNGs. Only the instrumentation changed; production/UI/main APK hashes remain unchanged. Corrected device run is pending root.

Final phone acceptance PASS: corrected v2 actual GPU capture produced 11 directly reviewed PNG states with legacy shader success and nonempty reopened body; source/selected recording integrity checks pass. V1 screenshot false-positive remains preserved. Device synthetic sole clearance +0.2060845 m and root lift +0.25 m demonstrate no new clamp. Root verified the main APK already matched the candidate (no root main installation) and cold-opened the actual app. See `review/final-independent-review.json` and `device-final-integrity.json`.
