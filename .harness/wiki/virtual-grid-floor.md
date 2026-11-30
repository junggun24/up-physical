# Virtual grid floor

**Fact (2026-11-19):** Both 3D renderers share fixed `FloorGrid` geometry: Y=-0.945 m, 25 cm cells, 1 m major lines, 6 m extent. Height is a display convention approximately 2 mm below the authored athlete neutral sole, not a measured scene floor. Thin translucent lines use depth testing without writing depth and have no pose/time input.

**Intent:** Preserve raised feet and motion. Do not clamp feet, move the root, add ground IK, or track the lowest foot to reposition this grid. Existing retargeting, landing and v7 motion correction are unchanged. Hip-relative poses do not establish real jump height.

**Procedure:** `GridFloorTest` checks flat world geometry, line topology and generated unlit blended GLB. The bounded `gridFloorCapture` instrument branch checks actual phone render state, synthetic clearance, orbit/zoom/reset, missing body, reopen and legacy GLSL. Host QA proved all 435 selected recording outputs and synthetic rig motion unchanged. Full evidence and device status: [fixed grid floor solution](../solutions/2026-11-19-fixed-grid-floor.md).

**Fact (final phone gate):** Corrected v2 capture and independent direct review passed all 11 PNG states, including actual app cold-open, legacy GLSL/draw, grid-only and scene reopen. The first reopened capture was rejected because an initial empty frame was mistaken for the requested pose; the preserved v1 gap is resolved by actual-presentation synchronization and captured-body assertions (standing/reopened 10,637 pixels, grid-only 0). Installed main APK SHA matches the frozen candidate and saved recording hashes/pointer remain unchanged (`device-final-integrity.json`). Fine distant lines can alias; physical ground and real jump height remain unverified.
