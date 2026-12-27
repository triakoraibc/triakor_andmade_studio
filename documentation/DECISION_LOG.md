# Decision Log

| ID | Decision | Reason / current boundary |
|---|---|---|
| ADR-001 | Java 17 with Spring Boot 3.5.x | Compatible LTS runtime and Jakarta APIs |
| ADR-002 | React 19 with Vite | Lightweight web production build |
| ADR-003 | Python 3.12 for workers | P0 image worker consumes durable messages; full ImageCraft engine is out of scope |
| ADR-004 | PostgreSQL as system of record | Persistent asset, job, result, and outbox schema |
| ADR-005 | RabbitMQ 4.1 and Redis 7.4 | Local infrastructure; live outbox/consumer path tested; Flyway 18 support warning remains |
| ADR-006 | JDBC persistence and durable outbox | Persist job/publication intent atomically; publisher confirms before marking delivery |
| ADR-007 | HMAC signed download authorization | Short-lived, tenant/key-bound authorization for local object storage |
| ADR-008 | Tenant-scoped transaction context for forced RLS | `app.tenant_id` is set inside service transactions after application-level membership checks |
| ADR-009 | External JWT issuer | API validates issuer, signature, expiry, roles, and tenant claims; issuer provisioning and token refresh remain external |
| ADR-010 | Workspace-local filesystem object storage for development | Preserves originals locally; production S3-compatible storage is not certified |

P0 remains **NOT CERTIFIED**: the live processing contract passes, but final Android regression failed from host native-memory pressure and outage/object-backup/audit/production-storage gates remain. No P1 scope has begun.
