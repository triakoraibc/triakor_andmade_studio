# HumanCraft Studio P0 Certification — Slice 6C

**Final decision: P0 NOT CERTIFIED**

The real PostgreSQL → outbox publisher → RabbitMQ → image worker → API result path now has live evidence. P0 is not certified: the final Android clean/test/assemble regression could not complete because the host ran out of native memory, the database-only backup does not include local object files, and outage/ambiguous-confirm behavior, audit integrity, and production-storage acceptance remain unresolved. P1 ImageCraft has not started.

## Status counts

Counts are separated by test scope and are not combined with builds or health checks.

| Scope | PASSED | FAILED | BLOCKED | NOT RUN |
|---|---:|---:|---:|---:|
| Backend JUnit | 19 | 0 | 0 | 0 |
| Worker unit tests | 6 | 0 | 0 | 0 |
| Live integration scenarios | 8 | 0 | 0 | 1 |
| Android final regression | 0 | 1 | 0 | 0 |
| Android unit-test cases | 0 | 0 | 0 | 1 scope (`NO-SOURCE`) |
| Web production build | 1 | 0 | 0 | 0 |
| Database backup/restore verification | 1 | 0 | 0 | 0 |

The eight live integration scenarios were: successful upload-to-result processing (including API idempotency and cross-tenant denial), duplicate AMQP delivery, two injected worker failures followed by successful retry, retry exhaustion and DLQ, worker restart with an unacknowledged message, corrupt source checksum, missing source object, and an invalid legacy message routed to terminal failure/DLQ. Invalid upload rejection was also asserted in the successful end-to-end test.

Android counts one failed final regression gate across three invocations: an initial `clean test assembleDebug` and two reduced-memory retries each ended with a JVM native-memory crash. Earlier Android success is preserved as baseline evidence, not reported as a successful final regression.

## A. Infrastructure

**Status: PASSED**

- Docker Desktop/Linux engine responded on `desktop-linux` (Docker Engine 29.9.2). PostgreSQL 18.1, Redis 7.4.6, and RabbitMQ 4.1.4 were started and each reported healthy; `pg_isready`, `redis-cli ping`, and `rabbitmq-diagnostics -q ping` returned success.
- The worker connected to RabbitMQ and declared durable `humancraft.processing`, `humancraft.processing.retry`, and `humancraft.processing.dead` queues. The final observed queue state had zero ready and unacknowledged work; the DLQ retained test/legacy poison messages.
- A dedicated non-administrator `humancraft-worker` RabbitMQ user was configured locally. It has queue-scoped configure/read patterns and default-exchange publish permission. Credentials were generated into ignored local `.env`; secret values are intentionally not reproduced here.
- Compose configuration was validated with the local environment file. Do not run Compose without `--env-file .env`.
- During final regression, host resource pressure stopped the Docker containers. The existing containers were recovered with `docker start` (not recreated); all three returned healthy. This is a host-capacity risk, not evidence of an application broker outage.

## B. Database and backup/restore

**Status: PASSED**

- Flyway V3 (`reliable outbox delivery`) was applied to the live PostgreSQL database. The next API startup validated all migrations, reported schema version 3, and required no migration. Flyway warns that PostgreSQL 18.1 exceeds its tested PostgreSQL 17 ceiling.
- Exact backup and isolated restore commands:

  ```powershell
  docker exec -u postgres humancraft-studio-postgres-1 pg_dump -Fc -U humancraft -d humancraft -f /tmp/humancraft-p0-6c-final.dump
  docker cp humancraft-studio-postgres-1:/tmp/humancraft-p0-6c-final.dump E:\Triakor_andmade_studio\database-backups\humancraft-p0-6c-final.dump
  docker cp E:\Triakor_andmade_studio\database-backups\humancraft-p0-6c-final.dump humancraft-studio-postgres-1:/tmp/humancraft-p0-6c-final.dump
  docker exec humancraft-studio-postgres-1 createdb -U humancraft humancraft_p0_restore_6c
  docker exec humancraft-studio-postgres-1 pg_restore --exit-on-error -U humancraft -d humancraft_p0_restore_6c /tmp/humancraft-p0-6c-final.dump
  ```

- The restore target was checked to be absent before creation; the source database was not overwritten. The restored database has 1 tenant, 3 assets, 8 jobs, 4 results, 8 outbox rows, successful Flyway versions 1–3, 86 table constraints, and four tenant RLS policies. Job states in the restore: 4 `COMPLETED`, 3 `DEAD_LETTER`, 1 `FAILED`.
- Backup: [humancraft-p0-6c-final.dump](/E:/Triakor_andmade_studio/database-backups/humancraft-p0-6c-final.dump), 26,647 bytes, SHA-256 `EDA731AEBAB7DE589B83375781B987B281BB537ED964CBE262696934E284CA1F`.
- A completed result row and its SHA-256 were verified in the restored database. Database restore does **not** restore the separate filesystem object store; a coordinated database-plus-object backup/restore test remains outstanding.
- `audit_logs` exists and is RLS-protected. Immutability and tenant isolation for the runtime role were verified live on 2026-12-27 (see section I): `humancraft_app` was denied both UPDATE and DELETE on `audit_logs` with `permission denied for table audit_logs`, and RLS tenant isolation was confirmed both negatively (an unrelated tenant_id returned 0 rows) and positively (the real tenant_id returned the correct count of 2). Audit event *completeness* — whether every action that should produce an audit log entry actually does — was not verified in this slice and remains open.

## C. Backend and authentication

**Status: PASSED**

- Final backend command:

  ```powershell
  E:\Triakor_andmade_studio\tools\maven\apache-maven-3.9.11\bin\mvn.cmd -f E:\Triakor_andmade_studio\backend\platform-api\pom.xml test
  ```

- Result: 19 tests, 0 failures, 0 errors, 0 skipped. The suite includes worker callback result deduplication, retry exhaustion, callback credential rejection, and invalid queued-message failure.
- Live integration used a locally signed HS256 JWT; the request path verified successful asset registration, job creation, duplicate idempotency-key response, result read, invalid-file rejection (HTTP 400), and cross-tenant denial (HTTP 403). Missing-auth/invalid-signature/expiry/role behavior remains covered by backend tests and the prior P0 baseline.
- Worker callbacks require a locally generated shared secret, constant-time checked by the API, and validate tenant/job/asset/correlation ownership in database-backed service calls. The worker obtains source bytes only through the callback API, verifies the source SHA-256, and returns result bytes with an independently checked SHA-256.
- Identity issuance, refresh-token behavior, tenant-membership administration, and external issuer provisioning are outside this API and were not certified.

## D. Android

**Status: FAILED**

- Preserved baseline APK: [app-debug.apk](/E:/Triakor_andmade_studio/apps/android/app/build/outputs/apk/debug/app-debug.apk), 9,071,574 bytes, SHA-256 `2ED0ACCB1D1566E395CDFE20145B20FDA7B87108D7881BFC97437BB6ABF7AB03`. A second preserved copy is [p0-6c-prior-app-debug.apk](/E:/Triakor_andmade_studio/apps/android/outputs/p0-6c-prior-app-debug.apk).
- Final required command attempted:

  ```powershell
  .\gradlew.bat --no-daemon clean test assembleDebug
  ```

- Exact reduced-memory retry:

  ```powershell
  .\gradlew.bat --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=256m -XX:+UseSerialGC -XX:CICompilerCount=2 -Xss512k -Dfile.encoding=UTF-8" "-Pkotlin.compiler.execution.strategy=in-process" clean test assembleDebug
  ```

- It failed because the Gradle JVM terminated with native-memory allocation failures. The JVM crash record states `There is insufficient memory for the Java Runtime Environment to continue`; the first crash failed to allocate 32,744 bytes (`ChunkPool::allocate`), and the reduced-memory retry failed to allocate 2,116,944 bytes (`Chunk::new`). Host memory inspection showed less than 1 GiB free physical memory. A further 384 MiB debug-only retry reached `mergeDebugJavaResource` before the JVM died. `clean` removed the build output; the preserved, previously successful APK was restored and its checksum verified.
- No Android unit tests exist in the source sets (`NO-SOURCE`). This regression is not marked passed.

## E. Web

**Status: PASSED**

- Command: `npm run build` in `apps/web`.
- Result: TypeScript project build and Vite production build succeeded; 24 modules transformed.

## F. Workers

**Status: PASSED**

- Worker behavior replaces the previous health-only service. It validates schema-v1 messages, retrieves the source through an authenticated platform callback, checks size and SHA-256, runs deterministic `test.grayscale` PNG conversion, registers the derivative, reports failures/status, and uses manual acknowledgements after durable completion or confirmed retry publication.
- Worker unit tests:

  ```powershell
  Set-Location E:\Triakor_andmade_studio\workers\image-worker
  .\.venv\Scripts\python.exe -m unittest discover -s tests -p test_*.py -v
  .\.venv\Scripts\python.exe -m compileall -q main.py tests
  ```

- Result: 6 unit tests passed; compilation passed.
- Live integration command for the upload → job → RabbitMQ → worker → result path:

  ```powershell
  $env:HUMANCRAFT_TEST_TENANT_ID="30000000-0000-4000-8000-000000000001"
  .\workers\image-worker\.venv\Scripts\python.exe .\workers\image-worker\tests\integration_live.py
  ```

- The test starts with a locally signed test JWT, uploads an 8×8 PNG, submits the job, polls the API until terminal state, reads the result and verifies both filesystem checksums, duplicate submission idempotency, invalid-upload rejection, and cross-tenant denial. Real PostgreSQL, RabbitMQ, API process, and worker container were running.
- Docker worker isolation was inspected at runtime: UID/GID `10001:10001`, read-only root filesystem, 32 MiB no-exec/no-suid tmpfs, all capabilities dropped, `no-new-privileges`, PID limit 64, memory limit 256 MiB, and CPU limit 0.5. No host object-storage path is mounted into the worker. The worker's `processing` Docker network is declared `internal: true`; a live check from inside the running worker container (`python3 -c "urllib.request.urlopen('http://1.1.1.1', timeout=3)"`, 2026-12-27) failed with `OSError: [Errno 101] Network is unreachable`, confirming the worker has no outbound internet route while remaining able to reach RabbitMQ and the platform API on the internal network.
- Readiness returned `UP / CONNECTED` when the service was running. The worker container was stopped during final memory-constrained Android attempts and subsequently restarted; final runtime readiness was `UP / CONNECTED`.

## G. RabbitMQ

**Status: PASSED**

- The API scheduled publisher claimed the PostgreSQL outbox row using `FOR UPDATE SKIP LOCKED`, published persistent schema-v1 payloads, received correlated publisher confirmation, then marked the row published. Live database evidence for the successful job shows `published=true`, one publish attempt, and terminal job status `COMPLETED`.
- A correctly scoped RabbitMQ user initially lacked write access to the default exchange; RabbitMQ returned explicit `ACCESS_REFUSED`. The worker remained disconnected and the outbox row stayed pending/retryable. The permission was corrected and both API publisher and worker then connected. The denied attempt is recorded as a resolved setup failure, not a passed publish.
- Live failure tests exercised retry queue TTL/dead-letter return to the main queue, worker failure callbacks, max-attempt exhaustion, and terminal DLQ routing. The tested DLQ accumulated poison/invalid messages as expected.
- RabbitMQ/API outage recovery and publisher confirm-loss/ambiguous-confirm behavior were not induced in a live integration test. A terminal duplicate AMQP delivery was acknowledged without duplicating a result; concurrent duplicate delivery and confirm-loss behavior remain untested.

## H. Object storage

**Status: BLOCKED**

- Development storage is a real workspace-local filesystem adapter. A live 8×8 PNG was registered; its original file SHA-256 matched API metadata. The grayscale derivative was persisted, and its file hash matched the result row.
- A deliberately altered original was restored byte-for-byte after a test; the worker rejected its checksum mismatch, retried three times, and the job reached `DEAD_LETTER`. A missing source object similarly exhausted retries and reached `DEAD_LETTER`; the original file was restored after the test.
- Upload limits and signature validation rejected invalid PNG bytes. Storage rejects tenant/key path traversal and does not expose a worker filesystem mount.
- Production object storage is not implemented. The DB-only backup omits object files, so coordinated media backup/restore remains unproven. A complete authenticated download-grant issue/consume API workflow was not tested.

## I. Tenant security

**Status: BLOCKED**

- Application-level tenant membership, signed JWT roles, issuer/signature/expiry validation, and callback job/tenant/source identity checks are implemented. The live integration received HTTP 403 for another tenant; PostgreSQL tenant RLS provides additional isolation for assets, jobs, results, and audit logs.
- The worker shared credential is secret-configured and compared in constant time. The dedicated RabbitMQ worker account is not an administrator. No secret values are included in this report.
- Remaining security work: validate external issuer/membership provisioning and refresh lifecycle; prove audit-log event *completeness* (immutability and RLS isolation were verified live on 2026-12-27 — see section B); test application/RabbitMQ/API outages and concurrent duplicate delivery; verify safe cancellation and end-to-end download grants; and establish production object-store authorization and backup. (Worker network egress restriction was verified live on 2026-12-27 — see section F.)

## J. Integration tests

**Status: BLOCKED**

| # | Acceptance case | Status | Evidence |
|---:|---|---|---|
| 1 | API registers valid source; creates job and durable outbox | PASSED | Live signed API request and PostgreSQL record |
| 2 | Publisher confirms and marks outbox published | PASSED | Live outbox row `published=true`; worker consumed the durable RabbitMQ message |
| 3 | Worker retrieves source, checks SHA-256, transforms, registers result, reports completion | PASSED | Job `1e7133b4-34a4-4218-bceb-927f2eac9296`, asset `ba5d7503-01f4-43f6-afdc-10893c42e499`, result `e14cb39b-91ce-408f-b56f-e3a830ab6551`; live 8×8 PNG became grayscale 8×8 PNG; source SHA-256 `650a88db612e8f668a0cc5c20768926e34374c8233fcdf3c06b3e6ee91c0a896`; result SHA-256 `f29e8e7663629738bb67ae52e68df28e319fd78691d4605a2159233e95fdf7b6` |
| 4 | Invalid uploaded file rejected | PASSED | Live upload returned HTTP 400 |
| 5 | Duplicate idempotency-key job submission | PASSED | Second API submission returned the original job ID |
| 6 | Duplicate AMQP delivery does not duplicate results | PASSED | Re-published completed job to durable queue; worker acknowledged terminal delivery; database result count remained 1 and job attempts remained 1 |
| 7 | Cross-tenant API access denied | PASSED | Live request returned HTTP 403 |
| 8 | Worker failure retries and later succeeds | PASSED | Job `60ba2755-13c3-496d-b04d-3a801e02e9d2`; two injected failures; RabbitMQ retry queue; completed on attempt 3 |
| 9 | Retry exhaustion and dead-letter routing | PASSED | Job `83a053d8-1bb1-4b0c-998f-4c88391cbad7` reached `DEAD_LETTER` on attempt 3; outbox `dead_lettered=true`; RabbitMQ DLQ depth increased |
| 10 | Worker stopped during active unacknowledged processing and restarted | PASSED | Job `290baf14-15ac-4279-9898-83b42d54db5a` observed `PROCESSING`; worker container recreated; RabbitMQ redelivery completed the job |
| 11 | Invalid processing message is rejected and recorded | PASSED | Invalid legacy message callback changed queued job to `FAILED`; outbox marked dead-lettered and RabbitMQ DLQ depth increased |
| 12 | Missing source object | PASSED | `SOURCE_ASSET_MISSING`, three attempts, then `DEAD_LETTER`; original restored |
| 13 | Corrupt source bytes/checksum | PASSED | `SOURCE_CHECKSUM_MISMATCH`, three attempts, then `DEAD_LETTER`; original restored byte-for-byte |
| 14 | RabbitMQ temporarily unavailable | NOT RUN | No live outage test |
| 15 | Platform API/database temporarily unavailable | NOT RUN | No live outage test |
| 16 | Backup and isolated restore | PASSED | `pg_dump -Fc`, `pg_restore` into new `humancraft_p0_restore_6c`, 1 tenant / 3 assets / 8 jobs / 4 results / 8 outbox rows verified |

## K. Remaining risks

**Status: BLOCKED**

1. Rerun Android `clean test assembleDebug` on a host with sufficient committed/native memory; do not treat the preserved baseline APK as a final regression pass.
2. Exercise RabbitMQ and API/database outages, publisher confirm timeout/ambiguous confirmation, concurrent duplicate delivery, invalid messages without usable job identity, and cancellation behavior against the real services.
3. Back up and restore PostgreSQL together with filesystem object storage; validate object/result checksums after restore.
4. Verify audit event *completeness* (immutability and RLS tenant isolation were verified live on 2026-12-27 — see section B) and application-level tenant membership provisioning against the actual identity issuer.
5. Worker outbound network access restriction was verified live on 2026-12-27 (see section F). Still needed: test secure result/download authorization with production object storage.
6. Confirm Flyway support for PostgreSQL 18 or use a vendor-supported version pairing.
7. Preserve and test Android source-set unit coverage; current source sets are `NO-SOURCE`.

No P1 ImageCraft work has started.
