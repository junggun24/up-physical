# Local device replay fixtures

The optional `dongjak-20261119.json.gz` in this directory contains 435 on-device derived frames with 420 detections. An authorized local copy can be used to reproduce its terminal arm, pelvis, and cache-seek regressions. Those tests report a JUnit skip when the fixture is absent.

The motion core has a separate optional `core-motion/src/test/resources/motion/return-bilateral-swap.json.gz` fixture with five device observations. The public suite still runs the generated turn controls and shareable jump-rope regression. Both optional fixtures are ignored by Git.
