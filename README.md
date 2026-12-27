# HumanCraft Studio

## P0 certification status

**P0 NOT CERTIFIED.** The outbox publisher and image worker now complete a live PostgreSQL/RabbitMQ/API processing lifecycle, with retry, dead-letter, source-integrity, duplicate-delivery, and worker-restart evidence. Certification remains blocked by the final Android native-memory regression failure, untested service outages and concurrent duplicate delivery, unvalidated backup/restore recovery, and remaining production identity/storage/network-security work. P1 ImageCraft has not started.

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

## Asset and result downloads

Asset and result metadata responses do not expose object-storage keys. To download bytes, first request a tenant-authorized grant from `GET /api/v1/assets/{assetId}/download-grant` or `GET /api/v1/jobs/{jobId}/result/download-grant`. Grants expire after five minutes and are bound to the tenant and resource. Send the returned grant in the `X-Download-Grant` header to `GET /api/v1/assets/download?assetId={assetId}` or `GET /api/v1/jobs/{jobId}/result/download`; never put grants in URLs.

Local filesystem storage remains the default. To use S3-compatible storage, set `OBJECT_STORAGE_PROVIDER=s3`, configure a pre-created private bucket with `OBJECT_STORAGE_S3_BUCKET` and `OBJECT_STORAGE_S3_REGION`, and use the AWS default credential chain (preferred) or provide both optional `OBJECT_STORAGE_S3_ACCESS_KEY` and `OBJECT_STORAGE_S3_SECRET_KEY` values through the ignored `.env` or the deployment secret manager. Set `OBJECT_STORAGE_S3_ENDPOINT` and `OBJECT_STORAGE_S3_PATH_STYLE=true` for compatible endpoints that require path-style requests. The adapter sends server-side AES-256 encryption requests. Production bucket policy must also enforce private access, TLS, encryption at rest, and appropriate versioning/retention; never grant public object access.

## Backup and isolated restore

`scripts/backup-platform.ps1` and `scripts/restore-platform.ps1` support the local filesystem storage provider only; they refuse S3 configuration. A backup stops the API and image worker if they were running, verifies there are no other database sessions, captures the database and local objects, and restarts those services afterward. Run it during a maintenance window with all other database and object writers quiesced. Backups and restore destinations must remain inside this project on E:.

Restore is limited to a new database named with the `humancraft_restore_` prefix and a previously unused object directory, so it does not target the normal application database or overwrite existing files. Example:

```powershell
.\scripts\backup-platform.ps1 -BackupDirectory .\backups\validation
.\scripts\restore-platform.ps1 `
  -BackupDirectory .\backups\validation `
  -RestoreDatabaseName humancraft_restore_validation `
  -RestoreObjectRoot .\backend\platform-api\data\restore-validation
```

These scripts have not been run against production data. S3 backup/restore and full isolated recovery certification remain outstanding.
