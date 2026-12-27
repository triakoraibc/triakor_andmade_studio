# Architecture

## Runtime

- React web client and Kotlin/Jetpack Compose Android client target the versioned platform API.
- Spring Boot API verifies configured HS256 JWT issuer, signature, expiration, roles, and tenant-membership claims.
- PostgreSQL stores tenant-scoped asset/job/result state and a durable publication outbox. Service transactions set PostgreSQL tenant context for forced RLS.
- The Spring publisher claims outbox rows with leases/`SKIP LOCKED`, publishes persistent messages, waits for correlated broker confirms, and only then marks rows published. Publish failures retain retry state.
- The Python image worker consumes durable RabbitMQ messages, checks source checksums, runs the P0-only deterministic `test.grayscale` operation, posts status/results to the API, and acknowledges only after durable completion or confirmed retry scheduling.
- Retry and dead-letter queues are durable. Worker restart returns unacknowledged work to RabbitMQ for redelivery; API callbacks and result registration are tenant/job bound and idempotent.
- Worker container runs non-root with read-only root filesystem, dropped capabilities, no-new-privileges, and CPU/memory/PID limits. Egress remains unrestricted.
- A persistent local filesystem adapter stores original and derivative media in development. Production S3-compatible storage is not implemented.

## Security boundaries

- Tenant ownership is checked against signed JWT `tenant_ids` claims in the application before service calls; PostgreSQL RLS is defense in depth, not the sole authorization check.
- Roles are mapped from signed JWT role claims and enforced on API routes. Identity issuance, refresh tokens, membership administration, and issuer provisioning are external responsibilities.
- Asset uploads enforce size and supported-file signatures, persist SHA-256 metadata, and preserve the original object.
- Local storage uses tenant-bound keys and HMAC time-limited download grants. The complete grant issuance/consumption API flow and production storage provider remain incomplete.
- Worker shared-token authentication is separate from user JWT authentication; external identity provisioning and refresh remain external.

## P0 certification

The end-to-end processing lifecycle and post-V3 PostgreSQL restore passed live checks. Final Android regression failed from host native-memory pressure; outage and duplicate-delivery cases, object-store backup, audit integrity, and production storage remain open. See [P0_CERTIFICATION.md](../P0_CERTIFICATION.md).
