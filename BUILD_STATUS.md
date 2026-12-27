# Build and Runtime Status

Overall certification: **P0 NOT CERTIFIED**.

| Component | Status | Evidence |
|---|---|---|
| Android | FAILED | Final clean/test/assemble JVM crashed on native memory allocation; earlier APK preserved and checksum verified; test sources `NO-SOURCE` |
| Platform API | PASSED | Maven test suite: 19 passed, 0 failed |
| API/PostgreSQL/RabbitMQ/worker live path | PASSED | Outbox publisher confirm, actual worker, persisted derivative, retry, exhaustion/DLQ, restart, source integrity, invalid message and tenant denial verified |
| Web | PASSED | Production `npm run build` |
| Worker syntax | PASSED | `python -m compileall -q main.py` |
| Worker behavior/tests | PASSED | 6 focused worker tests; restricted container; live worker readiness and processing verified |
| Docker services | PASSED | PostgreSQL, Redis, RabbitMQ runtime health verified; containers recovered after host resource pressure |
| Flyway | PASSED | V3 applied; repeated startup reports schema current |
| PostgreSQL backup/restore | PASSED | V3 custom dump restored to separate DB; records and schema verified; filesystem objects not included |
| RabbitMQ | PASSED | Durable topology, publisher confirms, worker ack, retry/DLQ and restart redelivery live |
| Remaining integration gates | BLOCKED | Rabbit/API outage, concurrent broker delivery, object backup, audit integrity, and Android final build remain open |

Detailed evidence and exact commands: [P0_CERTIFICATION.md](P0_CERTIFICATION.md) and [TEST_RESULTS.md](TEST_RESULTS.md).
