# Test Results — P0 Slice 6C

## Final evidence

| Area | Command/evidence | Result |
|---|---|---|
| Platform API | `tools\maven\apache-maven-3.9.11\bin\mvn.cmd -f backend\platform-api\pom.xml test` | PASSED: 19 tests, 0 failures/errors/skips |
| Worker unit tests | `python -m unittest discover -s tests -p test_*.py -v` in `workers\image-worker` | PASSED: 6 tests |
| Worker syntax | `python -m compileall -q main.py tests` | PASSED |
| Live success path | `python tests\integration_live.py` with actual API, PostgreSQL, RabbitMQ and Compose worker | PASSED: upload, outbox, broker publish/confirm, processing, derivative, result, duplicate submit, bad-file rejection and cross-tenant denial |
| Live duplicate delivery | Persistent schema-v1 message republished for a completed job | PASSED: worker acknowledged terminal job; job attempts stayed 1 and result count stayed 1 |
| Live retry / exhaustion | `WORKER_TEST_FAIL_JOB_ID`, then `WORKER_TEST_FAIL_FIRST_ATTEMPTS=2` and `=99` in ignored local `.env` | PASSED: attempt-3 success after two failures; separate job reached `DEAD_LETTER` on attempt 3 and RabbitMQ DLQ |
| Live worker restart | Worker container recreated while job was PROCESSING and message unacknowledged | PASSED: RabbitMQ redelivery completed the job |
| Live source validation | Temporarily altered and temporarily removed an existing source object; bytes restored in `finally` | PASSED: checksum mismatch and missing-source cases each exhausted retry and reached DLQ |
| Invalid queued message | Persistent malformed legacy payload to existing queued job | PASSED: API recorded `FAILED`, outbox marked dead-lettered, RabbitMQ DLQ increased |
| Flyway | API startup against PostgreSQL 18.1; schema history and repeated startup | PASSED: V3 applied once; next startup reports current; PostgreSQL 18 support warning remains |
| PostgreSQL backup/restore | `pg_dump -Fc`; `pg_restore --exit-on-error` into new `humancraft_p0_restore_6c` | PASSED: 1 tenant, 3 assets, 8 jobs, 4 results, 8 outbox rows; versions 1–3 successful |
| Web | `npm run build` in `apps\web` | PASSED |
| Android | `.\gradlew.bat --no-daemon clean test assembleDebug` | FAILED: Gradle JVM native-memory allocation crash; two reduced-memory retries also crashed |
| Android unit tests | Gradle `testDebugUnitTest` | NOT RUN: Android test sources are `NO-SOURCE` |
| RabbitMQ outage / API outage | Not exercised against live stack | NOT RUN |

## Status counts

| Scope | PASSED | FAILED | BLOCKED | NOT RUN |
|---|---:|---:|---:|---:|
| Backend JUnit | 19 | 0 | 0 | 0 |
| Worker unit tests | 6 | 0 | 0 | 0 |
| Live integration scenarios | 8 | 0 | 0 | 1 (outage scenarios) |
| Android final regression | 0 | 1 | 0 | 0 |
| Android unit-test scope | 0 | 0 | 0 | 1 (`NO-SOURCE`) |
| Web build | 1 | 0 | 0 | 0 |
| DB backup/restore | 1 | 0 | 0 | 0 |

The Android baseline APK remains preserved at `apps/android/app/build/outputs/apk/debug/app-debug.apk` (9,071,574 bytes, SHA-256 `2ED0ACCB1D1566E395CDFE20145B20FDA7B87108D7881BFC97437BB6ABF7AB03`). It is not counted as a final regression pass. One Android regression gate failed across three invocations; JVM error logs reported native-memory allocation failures and the host had less than 1 GiB free memory during attempts.

The PostgreSQL backup is `database-backups/humancraft-p0-6c-final.dump` (26,647 bytes, SHA-256 `EDA731AEBAB7DE589B83375781B987B281BB537ED964CBE262696934E284CA1F`). Its restore does not include local filesystem assets/results.

See [P0_CERTIFICATION.md](P0_CERTIFICATION.md) for section-by-section findings, exact commands, integration records/checksums, and unresolved blockers. Final decision: **P0 NOT CERTIFIED**.
