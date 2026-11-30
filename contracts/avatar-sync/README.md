# Avatar sync

The phone decodes video locally. Only world-coordinate motion JSON crosses this boundary. The API reads bounded JSON in memory, validates a fixed schema and writes canonical typed data to PostgreSQL (migration 0006). It creates no media file or video bucket. Deployments must disable upstream request-body spooling, recording and body logs; historical uploads require separate inventory and deletion by their owner.

All routes are scoped to the authenticated user. Production requires HTTPS and a Bearer JWT. The avatar API requires a Bearer JWT in development as well. LISTEN_HOST defaults to 127.0.0.1; configure an explicit address for a TLS-proxied deployment.

1. PUT /v1/motions/{capture_id}/index with a v1.1 MotionRecordingIndex, up to 4 MiB.
2. PUT /v1/motions/{capture_id}/chunks/{ordinal} with a v1.0 MotionPreview, up to 16 MiB, matching the corresponding index entry. Ordinals start at zero. Each frame contains its timestamp and either 33 world landmarks with x/y/z/visibility or null. Omit image_landmarks or send null.
3. POST /v1/motions/{capture_id}/complete with an empty body. The server exposes a track after every chunk and at least one observed pose is present.
4. GET /v1/motions returns {"motions":[{"capture_id":"…","duration_us":123}]} (latest 100 complete tracks). GET the index and ordinal chunks at the same paths as above for replay.

PUT and completion return 200 for success including identical retries. A conflicting immutable index/chunk or incomplete publication returns 409. An absent or other-owner resource returns 404. Video/multipart is rejected; POST /v1/captures returns 410. Results express estimated movement and visibility; no scoring is performed.

The API allowlist includes the legacy v1, chunked v2 and local SDR/HDR preprocessing v3
pipeline IDs. Deploy the updated API before syncing a newly generated 0.2.1 motion.
Existing recordings retain their original pipeline ID and source/model hashes. The adaptive 240fps pipelines are accepted by the updated API with a maximum of 240fps. The chunk limit remains 600 observations.
