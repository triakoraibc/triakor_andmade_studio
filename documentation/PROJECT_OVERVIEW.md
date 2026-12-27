# Project Overview

HumanCraft Studio is a multi-tenant media platform foundation with a React web client, Kotlin Android client, Spring Boot API, PostgreSQL, local development storage, and a Python worker project.

## Current release boundary

- P0 establishes reproducible builds, asset registration, tenant authorization, persistent job/outbox state, database recovery, and local infrastructure.
- Backend/worker tests, web build, live API/PostgreSQL/RabbitMQ/worker checks, and database backup/restore have passed. The previous Android build remains preserved, but the final Android regression failed.
- P0 is **NOT CERTIFIED**: live outbox → RabbitMQ → image worker → API result processing is implemented and verified, but Android final regression failed from native-memory exhaustion and outage, object-backup, audit-integrity, and production-storage gates remain open.
- Identity issuance, refresh-token lifecycle, tenant membership administration, production object storage, and worker egress restriction are not complete.
- P1 ImageCraft has not started.

See [P0_CERTIFICATION.md](../P0_CERTIFICATION.md) for the full acceptance matrix and outstanding blockers.
