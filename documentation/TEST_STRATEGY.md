# Test Strategy

## P0 evidence

- Backend Maven tests exercise lifecycle, retry/exhaustion, idempotency, tenant access, invalid/missing assets, result registration, restart recovery, persistence, JWT signature/expiry, callbacks and malformed queued messages.
- Live integration uses real PostgreSQL, RabbitMQ, the API process, and the Compose worker. It verifies source registration, outbox confirms, grayscale result persistence, retries/DLQ, restart redelivery, corrupt/missing source, invalid messages, duplicate submission, and cross-tenant denial.
- Android build gate is `clean test assembleDebug`; final run failed from JVM native-memory exhaustion. Current Android test source sets are `NO-SOURCE`.
- Web production build runs with `npm run build`.
- Worker tests run with `python -m unittest discover -s tests -p test_*.py -v`, plus Python `compileall`.
- PostgreSQL backup/restore is tested with a custom-format dump and a newly created disposable database. Do not restore into the source database.
- Live RabbitMQ topology and application publisher/consumer behavior are tested; outages, ambiguous confirms, and concurrent duplicate AMQP redelivery remain open cases.

## Required before P0 certification

Before P0 certification, complete Android regression on a host with sufficient memory; test RabbitMQ/API outage and ambiguous confirm behavior; exercise concurrent duplicate AMQP delivery; test coordinated object-store backup/restore, audit integrity, and production object-store authorization.

Backend service tests are in `backend/platform-api/src/test/java/com/humancraft/platform/ProcessingIntegrationTest.java`. Results and status distinctions are in [P0_CERTIFICATION.md](../P0_CERTIFICATION.md).
