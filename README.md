# HumanCraft Studio

## P0 certification status

**P0 NOT CERTIFIED.** The outbox publisher and image worker now complete a live PostgreSQL/RabbitMQ/API processing lifecycle, with retry, dead-letter, source-integrity, duplicate-delivery, and worker-restart evidence. Certification remains blocked by the final Android native-memory regression failure, untested service outages and concurrent duplicate delivery, database-only backup (object files excluded), and remaining production identity/storage/network-security work. P1 ImageCraft has not started.

See [P0_CERTIFICATION.md](P0_CERTIFICATION.md) for exact evidence, status counts, commands, integration results, and remaining risks.

## Phase 0 quick start

Configure local values in `.env` using `.env.example` as a template. Do not commit credentials.

```powershell
docker compose --env-file .env -f infrastructure/docker/docker-compose.yml up -d postgres redis rabbitmq
Get-Content .env | ForEach-Object { if ($_ -match '^\s*([^#=]+)=(.*)$') { [Environment]::SetEnvironmentVariable($matches[1].Trim(), $matches[2], 'Process') } }
Set-Location backend/platform-api
..\..\tools\maven\apache-maven-3.9.11\bin\mvn.cmd spring-boot:run
Set-Location ..\..\apps\web
npm install
npm run dev
```

The API requires `JWT_ISSUER`, `JWT_HMAC_SECRET`, `OBJECT_STORAGE_SIGNING_SECRET`, and worker/RabbitMQ credentials; see `.env.example`. The Compose image worker consumes durable processing messages. Start the API with values from the ignored local `.env`, then run `docker compose --env-file .env -f infrastructure/docker/docker-compose.yml up -d`.
