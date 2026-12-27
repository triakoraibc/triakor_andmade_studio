package com.humancraft.platform;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.security.MessageDigest;
import java.sql.Connection;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.postgresql.util.PGobject;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProcessingService {
    public record JobError(String code, String message, boolean retryable, int attempt) {}

    private final AssetService assets;
    private final ObjectStorage storage;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final Map<String, Map<String, Object>> jobs = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> results = new ConcurrentHashMap<>();
    private final Deque<Map<String, Object>> queue = new ArrayDeque<>();
    private final Deque<Map<String, Object>> deadLetter = new ArrayDeque<>();

    public ProcessingService(AssetService assets, ObjectStorage storage, JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.assets = assets;
        this.storage = storage;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public synchronized Map<String, Object> submit(String tenantId, String assetId, String idempotencyKey,
                                                    String correlationId, String operation) {
        UUID tenantUuid = UUID.fromString(tenantId);
        UUID assetUuid = UUID.fromString(assetId);
        setTenantContext(tenantId);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key is required");
        }
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = UUID.randomUUID().toString();
        }
        // Serialize this tenant's idempotency check across API instances.
        if (jdbc.queryForList("SELECT id FROM tenants WHERE id = ? FOR UPDATE", tenantUuid).isEmpty()) {
            throw new SecurityException("Tenant does not exist");
        }
        Map<String, Object> existing = jobs.get(tenantId + ":" + idempotencyKey);
        if (existing == null) {
            try {
                existing = loadJob(jdbc.queryForMap("""
                    SELECT * FROM processing_jobs WHERE tenant_id = ? AND idempotency_key = ?
                    """, tenantUuid, idempotencyKey));
                jobs.put(tenantId + ":" + idempotencyKey, existing);
            } catch (org.springframework.dao.EmptyResultDataAccessException ignored) {
                existing = null;
            }
        }
        if (existing != null) return Map.copyOf(existing);

        Map<String, Object> asset = assets.get(tenantId, assetId);
        String storageKey = (String) asset.get("storageKey");
        if (!storage.exists(tenantId, storageKey)) throw new SecurityException("Missing source asset");

        Map<String, Object> job = new ConcurrentHashMap<>();
        String id = UUID.randomUUID().toString();
        job.put("id", id);
        job.put("tenantId", tenantId);
        job.put("assetId", assetId);
        job.put("idempotencyKey", idempotencyKey);
        job.put("correlationId", correlationId);
        job.put("operation", operation);
        job.put("status", "QUEUED");
        job.put("attempts", 0);
        job.put("maxAttempts", 3);
        job.put("createdAt", Instant.now().toString());
        job.put("updatedAt", Instant.now().toString());
        jdbc.update("""
            INSERT INTO processing_jobs
            (id, tenant_id, asset_id, idempotency_key, correlation_id, operation, status, attempts, max_attempts)
            VALUES (?, ?, ?, ?, ?, ?, 'QUEUED', 0, 3)
            """, UUID.fromString(id), tenantUuid, assetUuid, idempotencyKey, correlationId, operation);
        jdbc.update("""
            INSERT INTO durable_queue_outbox (tenant_id, job_id, payload)
            VALUES (?, ?, ?)
            """, tenantUuid, UUID.fromString(id), jsonParameter(json(Map.of(
                "schemaVersion", 1,
                "jobId", id,
                "tenantId", tenantId,
                "assetId", assetId,
                "correlationId", correlationId,
                "operation", operation
            ))));
        jobs.put(tenantId + ":" + idempotencyKey, job);
        queue.addLast(Map.of(
            "schemaVersion", 1,
            "jobId", id,
            "tenantId", tenantId,
            "assetId", assetId,
            "correlationId", correlationId,
            "operation", operation
        ));
        audit(tenantId, "platform-api", "PROCESSING_JOB_CREATED", "PROCESSING_JOB", id,
            Map.of("assetId", assetId, "correlationId", correlationId, "operation", operation));
        return Map.copyOf(job);
    }

    @Transactional
    public synchronized Map<String, Object> consumeOne(String tenantId, String workerId) {
        UUID tenantUuid = UUID.fromString(tenantId);
        setTenantContext(tenantId);
        while (!queue.isEmpty()) {
            Map<String, Object> message = queue.removeFirst();
            if (!tenantId.equals(message.get("tenantId"))) {
                queue.addLast(message);
                continue;
            }
            Map<String, Object> job = findById(tenantId, (String) message.get("jobId"));
            if (job == null || "COMPLETED".equals(job.get("status")) || "CANCELLED".equals(job.get("status"))) continue;
            int attempts = (Integer) job.get("attempts") + 1;
            job.put("attempts", attempts);
            job.put("status", "PROCESSING");
            job.put("workerId", workerId);
            job.put("leaseExpiresAt", Instant.now().plusSeconds(300).toString());
            job.put("updatedAt", Instant.now().toString());
            jdbc.update("""
                UPDATE processing_jobs
                SET attempts = ?, status = 'PROCESSING', worker_id = ?, lease_expires_at = ?, updated_at = now()
                WHERE id = ? AND tenant_id = ?
                """, attempts, workerId, java.sql.Timestamp.from(Instant.now().plusSeconds(300)),
                UUID.fromString((String) job.get("id")), tenantUuid);
            return Map.copyOf(job);
        }
        return null;
    }

    @Transactional
    public synchronized void complete(String tenantId, String jobId, Map<String, Object> resultMetadata) {
        UUID tenantUuid = UUID.fromString(tenantId);
        UUID jobUuid = UUID.fromString(jobId);
        setTenantContext(tenantId);
        Map<String, Object> job = findById(tenantId, jobId);
        if (job == null) throw new SecurityException("Job not found for tenant");
        if ("CANCELLED".equals(job.get("status"))) return;
        Map<String, Object> result = new ConcurrentHashMap<>();
        String assetId = (String) job.get("assetId");
        String resultKey = "results/" + jobId + ".bin";
        byte[] content = ((byte[]) resultMetadata.getOrDefault("content", new byte[0])).clone();
        storage.put(tenantId, resultKey, content, "application/octet-stream");
        result.put("id", UUID.randomUUID().toString());
        result.put("tenantId", tenantId);
        result.put("jobId", jobId);
        result.put("assetId", assetId);
        result.put("storageKey", resultKey);
        result.put("mediaType", "application/octet-stream");
        result.put("sizeBytes", content.length);
        result.put("sha256", sha256(content));
        result.put("metadata", resultMetadata);
        results.put(tenantId + ":" + jobId, result);
        job.put("status", "COMPLETED");
        job.remove("leaseExpiresAt");
        job.put("updatedAt", Instant.now().toString());
        jdbc.update("UPDATE processing_jobs SET status = 'COMPLETED', updated_at = now(), lease_expires_at = NULL WHERE id = ?", jobUuid);
        jdbc.update("""
            INSERT INTO processing_results
            (tenant_id, job_id, asset_id, storage_key, media_type, size_bytes, sha256)
            VALUES (?, ?, ?, ?, 'application/octet-stream', ?, ?)
            """, tenantUuid, jobUuid, UUID.fromString(assetId), resultKey, (long) content.length,
            sha256(content));
        audit(tenantId, "worker", "PROCESSING_RESULT_REGISTERED", "PROCESSING_RESULT", jobId,
            Map.of("jobId", jobId, "assetId", assetId, "sha256", sha256(content), "sizeBytes", content.length));
    }

    @Transactional
    public synchronized void fail(String tenantId, String jobId, String code, String message) {
        UUID jobUuid = UUID.fromString(jobId);
        setTenantContext(tenantId);
        Map<String, Object> job = findById(tenantId, jobId);
        if (job == null) throw new SecurityException("Job not found for tenant");
        int attempts = (Integer) job.get("attempts");
        int maxAttempts = (Integer) job.get("maxAttempts");
        Map<String, Object> error = Map.of(
            "code", code,
            "message", message,
            "retryable", attempts < maxAttempts,
            "attempt", attempts
        );
        job.put("lastError", error);
        if (attempts >= maxAttempts) {
            job.put("status", "DEAD_LETTER");
            deadLetter.addLast(Map.of("jobId", jobId, "tenantId", tenantId, "error", error));
            jdbc.update("UPDATE processing_jobs SET status = 'DEAD_LETTER', last_error = ?, updated_at = now() WHERE id = ?", jsonParameter(json(error)), jobUuid);
            jdbc.update("UPDATE durable_queue_outbox SET dead_lettered = TRUE, last_error = ? WHERE job_id = ?", jsonParameter(json(error)), jobUuid);
        } else {
            job.put("status", "RETRYING");
            queue.addLast(Map.of(
                "jobId", jobId,
                "tenantId", tenantId,
                "assetId", job.get("assetId"),
                "correlationId", job.get("correlationId"),
                "operation", job.get("operation")
            ));
            jdbc.update("UPDATE processing_jobs SET status = 'RETRYING', last_error = ?, updated_at = now() WHERE id = ?", jsonParameter(json(error)), jobUuid);
        }
        audit(tenantId, "worker", "PROCESSING_JOB_FAILED", "PROCESSING_JOB", jobId,
            Map.of("code", code, "status", job.get("status"), "attempt", attempts, "retryable", error.get("retryable")));
        job.put("updatedAt", Instant.now().toString());
    }

    @Transactional
    public synchronized void cancel(String tenantId, String jobId) {
        UUID tenantUuid = UUID.fromString(tenantId);
        UUID jobUuid = UUID.fromString(jobId);
        setTenantContext(tenantId);
        Map<String, Object> job = findById(tenantId, jobId);
        if (job == null) throw new SecurityException("Job not found for tenant");
        if ("PROCESSING".equals(job.get("status")) || "COMPLETED".equals(job.get("status"))) {
            throw new IllegalStateException("Job cannot be cancelled safely");
        }
        String previousStatus = (String) job.get("status");
        job.put("status", "CANCELLED");
        job.put("cancelledAt", Instant.now().toString());
        job.put("updatedAt", Instant.now().toString());
        jdbc.update("""
            UPDATE processing_jobs SET status = 'CANCELLED', cancelled_at = now(), updated_at = now()
            WHERE id = ? AND tenant_id = ?
            """, jobUuid, tenantUuid);
        audit(tenantId, "platform-api", "PROCESSING_JOB_CANCELLED", "PROCESSING_JOB", jobId,
            Map.of("previousStatus", previousStatus));
    }

    public synchronized void recoverWorkerRestart() {
        for (Map<String, Object> job : jobs.values()) {
            if ("PROCESSING".equals(job.get("status"))) {
                job.put("status", "QUEUED");
                job.remove("workerId");
                job.remove("leaseExpiresAt");
                job.put("updatedAt", Instant.now().toString());
                queueIfMissing(job);
                jdbc.update("""
                    UPDATE processing_jobs SET status = 'QUEUED', worker_id = NULL,
                        lease_expires_at = NULL, updated_at = now() WHERE id = ?
                    """, UUID.fromString((String) job.get("id")));
            }
        }
        for (Map<String, Object> row : jdbc.queryForList("""
                SELECT * FROM processing_jobs WHERE status IN ('QUEUED', 'PROCESSING', 'RETRYING')
                """)) {
            Map<String, Object> job = loadJob(row);
            jobs.put(job.get("tenantId") + ":" + job.get("idempotencyKey"), job);
            if ("PROCESSING".equals(job.get("status")) || "RETRYING".equals(job.get("status"))) {
                job.put("status", "QUEUED");
                job.remove("workerId");
                job.remove("leaseExpiresAt");
                jdbc.update("""
                    UPDATE processing_jobs SET status = 'QUEUED', worker_id = NULL,
                        lease_expires_at = NULL, updated_at = now() WHERE id = ?
                    """, UUID.fromString((String) job.get("id")));
            }
            queueIfMissing(job);
        }
    }

    @Transactional
    public Map<String, Object> beginWorkerAttempt(String tenantId, String jobId, String assetId,
                                                  String correlationId, String workerId) {
        UUID tenantUuid = UUID.fromString(tenantId);
        UUID jobUuid = UUID.fromString(jobId);
        UUID assetUuid = UUID.fromString(assetId);
        setTenantContext(tenantId);
        Map<String, Object> job = loadJob(jdbc.queryForMap("""
            SELECT * FROM processing_jobs WHERE tenant_id = ? AND id = ? FOR UPDATE
            """, tenantUuid, jobUuid));
        if (!assetId.equals(job.get("assetId")) || !correlationId.equals(job.get("correlationId"))) {
            throw new SecurityException("Processing message does not match the stored job");
        }
        String currentStatus = (String) job.get("status");
        int attempts = (Integer) job.get("attempts");
        if ("COMPLETED".equals(currentStatus) || "FAILED".equals(currentStatus)
                || "DEAD_LETTER".equals(currentStatus) || "CANCELLED".equals(currentStatus)) {
            return workerStatus(job, false);
        }
        if ("QUEUED".equals(currentStatus) || "RETRYING".equals(currentStatus)) {
            attempts++;
        } else if (!"PROCESSING".equals(currentStatus)) {
            throw new IllegalStateException("Unsupported job state for worker: " + currentStatus);
        }
        jdbc.update("""
            UPDATE processing_jobs
            SET status = 'PROCESSING', attempts = ?, worker_id = ?,
                lease_expires_at = ?, updated_at = now()
            WHERE tenant_id = ? AND id = ?
            """, attempts, workerId, java.sql.Timestamp.from(Instant.now().plusSeconds(300)),
            tenantUuid, jobUuid);
        job.put("status", "PROCESSING");
        job.put("attempts", attempts);
        job.put("workerId", workerId);
        job.put("updatedAt", Instant.now().toString());
        jobs.put(tenantId + ":" + job.get("idempotencyKey"), job);
        audit(tenantId, "image-worker", "PROCESSING_JOB_STARTED", "PROCESSING_JOB", jobId,
            Map.of("assetId", assetId, "correlationId", correlationId, "attempt", attempts, "workerId", workerId));
        return workerStatus(job, true);
    }

    @Transactional(readOnly = true)
    public WorkerSource getWorkerSource(String tenantId, String jobId) {
        UUID tenantUuid = UUID.fromString(tenantId);
        UUID jobUuid = UUID.fromString(jobId);
        setTenantContext(tenantId);
        Map<String, Object> job = loadJob(jdbc.queryForMap("""
            SELECT * FROM processing_jobs WHERE tenant_id = ? AND id = ?
            """, tenantUuid, jobUuid));
        if (!"PROCESSING".equals(job.get("status"))) {
            throw new IllegalStateException("Job is not in PROCESSING state");
        }
        Map<String, Object> asset = assets.get(tenantId, (String) job.get("assetId"));
        String storageKey = (String) asset.get("storageKey");
        byte[] content = storage.get(tenantId, storageKey);
        if (content == null) throw new IllegalArgumentException("Source asset is missing");
        return new WorkerSource(content, (String) asset.get("mediaType"), (String) asset.get("sha256"));
    }

    @Transactional
    public Map<String, Object> completeFromWorker(String tenantId, String jobId, byte[] content,
                                                   String mediaType, String suppliedSha256) {
        UUID tenantUuid = UUID.fromString(tenantId);
        UUID jobUuid = UUID.fromString(jobId);
        setTenantContext(tenantId);
        if (content.length == 0 || content.length > AssetService.MAX_UPLOAD_BYTES
                || !"image/png".equals(mediaType) || !AssetService.hasValidSignature(content, mediaType)) {
            throw new IllegalArgumentException("Worker result is not a valid PNG within the upload size limit");
        }
        if (suppliedSha256 == null || !suppliedSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Worker result checksum must be a SHA-256 hex digest");
        }
        String actualSha256 = sha256(content);
        if (!MessageDigest.isEqual(actualSha256.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                suppliedSha256.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
            throw new IllegalArgumentException("Result checksum does not match uploaded content");
        }
        Map<String, Object> job = loadJob(jdbc.queryForMap("""
            SELECT * FROM processing_jobs WHERE tenant_id = ? AND id = ? FOR UPDATE
            """, tenantUuid, jobUuid));
        if ("COMPLETED".equals(job.get("status"))) {
            Map<String, Object> existing = queryResult(tenantUuid, jobUuid);
            if (!actualSha256.equals(existing.get("sha256"))) {
                throw new IllegalStateException("A different result is already registered for this job");
            }
            return publicResult(existing);
        }
        if ("CANCELLED".equals(job.get("status"))) {
            return workerStatus(job, false);
        }
        if (!"PROCESSING".equals(job.get("status"))) {
            throw new IllegalStateException("Job must be PROCESSING before result registration");
        }

        String resultKey = "results/" + jobId + ".png";
        storage.put(tenantId, resultKey, content, mediaType);
        try {
            jdbc.update("""
                INSERT INTO processing_results
                (tenant_id, job_id, asset_id, storage_key, media_type, size_bytes, sha256, metadata)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, tenantUuid, jobUuid, UUID.fromString((String) job.get("assetId")), resultKey,
                mediaType, (long) content.length, actualSha256,
                jsonParameter(json(Map.of("operation", job.get("operation")))));
            jdbc.update("""
                UPDATE processing_jobs
                SET status = 'COMPLETED', lease_expires_at = NULL, updated_at = now()
                WHERE tenant_id = ? AND id = ? AND status = 'PROCESSING'
                """, tenantUuid, jobUuid);
        } catch (RuntimeException e) {
            try {
                storage.remove(tenantId, resultKey);
            } catch (RuntimeException cleanupError) {
                e.addSuppressed(cleanupError);
            }
            throw e;
        }
        Map<String, Object> result = queryResult(tenantUuid, jobUuid);
        job.put("status", "COMPLETED");
        jobs.put(tenantId + ":" + job.get("idempotencyKey"), job);
        audit(tenantId, "image-worker", "PROCESSING_RESULT_REGISTERED", "PROCESSING_RESULT", (String) result.get("id"),
            Map.of("jobId", jobId, "assetId", job.get("assetId"), "sha256", actualSha256, "sizeBytes", content.length));
        return publicResult(result);
    }

    @Transactional
    public Map<String, Object> failFromWorker(String tenantId, String jobId, String code,
                                               String message, boolean retryable) {
        UUID tenantUuid = UUID.fromString(tenantId);
        UUID jobUuid = UUID.fromString(jobId);
        setTenantContext(tenantId);
        Map<String, Object> job = loadJob(jdbc.queryForMap("""
            SELECT * FROM processing_jobs WHERE tenant_id = ? AND id = ? FOR UPDATE
            """, tenantUuid, jobUuid));
        String currentStatus = (String) job.get("status");
        if ("COMPLETED".equals(currentStatus) || "FAILED".equals(currentStatus)
                || "DEAD_LETTER".equals(currentStatus) || "CANCELLED".equals(currentStatus)) {
            return workerStatus(job, false);
        }
        boolean invalidQueuedMessage = "QUEUED".equals(currentStatus) && !retryable;
        if (!"PROCESSING".equals(currentStatus) && !"RETRYING".equals(currentStatus)
                && !invalidQueuedMessage) {
            throw new IllegalStateException("Job cannot fail from state " + currentStatus);
        }
        int attempts = (Integer) job.get("attempts");
        int maxAttempts = (Integer) job.get("maxAttempts");
        String status = retryable && attempts < maxAttempts ? "RETRYING"
            : retryable ? "DEAD_LETTER" : "FAILED";
        Map<String, Object> error = Map.of(
            "code", code,
            "message", message,
            "retryable", retryable,
            "attempt", attempts);
        jdbc.update("""
            UPDATE processing_jobs
            SET status = ?, last_error = ?, lease_expires_at = NULL, updated_at = now()
            WHERE tenant_id = ? AND id = ?
            """, status, jsonParameter(json(error)), tenantUuid, jobUuid);
        if ("FAILED".equals(status) || "DEAD_LETTER".equals(status)) {
            jdbc.update("""
                UPDATE durable_queue_outbox SET dead_lettered = TRUE, last_error = ?
                WHERE tenant_id = ? AND job_id = ?
                """, jsonParameter(json(error)), tenantUuid, jobUuid);
        }
        job.put("status", status);
        job.put("lastError", error);
        job.put("updatedAt", Instant.now().toString());
        jobs.put(tenantId + ":" + job.get("idempotencyKey"), job);
        audit(tenantId, "image-worker", "PROCESSING_JOB_FAILED", "PROCESSING_JOB", jobId,
            Map.of("code", code, "status", status, "attempt", attempts, "retryable", retryable));
        return workerStatus(job, "RETRYING".equals(status));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getJob(String tenantId, String jobId) {
        UUID tenantUuid = UUID.fromString(tenantId);
        UUID jobUuid = UUID.fromString(jobId);
        setTenantContext(tenantId);
        Map<String, Object> job;
        try {
            job = loadJob(jdbc.queryForMap("""
                SELECT * FROM processing_jobs WHERE tenant_id = ? AND id = ?
                """, tenantUuid, jobUuid));
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            throw new SecurityException("Job not found for tenant");
        }
        jobs.put(tenantId + ":" + job.get("idempotencyKey"), job);
        return Map.copyOf(job);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getResult(String tenantId, String jobId) {
        setTenantContext(tenantId);
        return publicResult(queryResult(UUID.fromString(tenantId), UUID.fromString(jobId)));
    }

    @Transactional
    public String createResultDownloadAuthorization(String tenantId, String jobId) {
        setTenantContext(tenantId);
        Map<String, Object> result = queryResult(UUID.fromString(tenantId), UUID.fromString(jobId));
        String authorization = storage.createDownloadAuthorization(
            tenantId, (String) result.get("id"), AssetService.DOWNLOAD_GRANT_TTL_SECONDS);
        audit(tenantId, "platform-api", "PROCESSING_RESULT_DOWNLOAD_GRANT_CREATED",
            "PROCESSING_RESULT", (String) result.get("id"),
            Map.of("jobId", jobId, "expiresInSeconds", AssetService.DOWNLOAD_GRANT_TTL_SECONDS));
        return authorization;
    }

    @Transactional
    public byte[] downloadResult(String tenantId, String jobId, String authorization) {
        setTenantContext(tenantId);
        Map<String, Object> result = queryResult(UUID.fromString(tenantId), UUID.fromString(jobId));
        String resultId = (String) result.get("id");
        if (!storage.authorizeDownload(tenantId, resultId, authorization)) {
            throw new SecurityException("Unauthorized result download");
        }
        byte[] content = storage.get(tenantId, (String) result.get("storageKey"));
        if (content == null) throw new IllegalArgumentException("Processing result is missing");
        String actualSha256 = sha256(content);
        if (content.length != ((Number) result.get("sizeBytes")).longValue()
                || !MessageDigest.isEqual(actualSha256.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                    result.get("sha256").toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
            throw new IllegalStateException("Stored result checksum does not match its registration");
        }
        audit(tenantId, "platform-api", "PROCESSING_RESULT_DOWNLOADED", "PROCESSING_RESULT", resultId,
            Map.of("jobId", jobId, "sha256", actualSha256, "sizeBytes", content.length));
        return content;
    }

    public int queueDepth() { return queue.size(); }
    public int deadLetterDepth() { return deadLetter.size(); }

    private Map<String, Object> findById(String tenantId, String jobId) {
        for (Map<String, Object> job : jobs.values()) {
            if (tenantId.equals(job.get("tenantId")) && jobId.equals(job.get("id"))) return job;
        }
        try {
            Map<String, Object> job = loadJob(jdbc.queryForMap(
                "SELECT * FROM processing_jobs WHERE tenant_id = ? AND id = ?",
                UUID.fromString(tenantId), UUID.fromString(jobId)));
            jobs.put(tenantId + ":" + job.get("idempotencyKey"), job);
            return job;
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            return null;
        }
    }

    private Map<String, Object> loadJob(Map<String, Object> row) {
        Map<String, Object> job = new ConcurrentHashMap<>();
        job.put("id", row.get("id").toString());
        job.put("tenantId", row.get("tenant_id").toString());
        job.put("assetId", row.get("asset_id").toString());
        job.put("idempotencyKey", row.get("idempotency_key"));
        job.put("correlationId", row.get("correlation_id"));
        job.put("operation", row.get("operation"));
        job.put("status", row.get("status"));
        job.put("attempts", ((Number) row.get("attempts")).intValue());
        job.put("maxAttempts", ((Number) row.get("max_attempts")).intValue());
        job.put("createdAt", row.get("created_at").toString());
        job.put("updatedAt", row.get("updated_at").toString());
        if (row.get("worker_id") != null) job.put("workerId", row.get("worker_id"));
        if (row.get("lease_expires_at") != null) job.put("leaseExpiresAt", row.get("lease_expires_at").toString());
        if (row.get("last_error") != null) job.put("lastError", row.get("last_error"));
        if (row.get("cancelled_at") != null) job.put("cancelledAt", row.get("cancelled_at").toString());
        return job;
    }

    private void queueIfMissing(Map<String, Object> job) {
        String id = (String) job.get("id");
        boolean queued = queue.stream().anyMatch(message -> id.equals(message.get("jobId")));
        if (!queued) {
            queue.addLast(Map.of(
                "jobId", id,
                "tenantId", job.get("tenantId"),
                "assetId", job.get("assetId"),
                "correlationId", job.get("correlationId"),
                "operation", job.get("operation")
            ));
        }
    }

    private Object auditJsonParameter(Map<String, Object> value) {
        try {
            String serialized = json(value);
            String database = jdbc.execute(Connection::getMetaData).getDatabaseProductName();
            if (!database.contains("PostgreSQL")) return serialized;
            PGobject parameter = new PGobject();
            parameter.setType("jsonb");
            parameter.setValue(serialized);
            return parameter;
        } catch (Exception e) {
            throw new IllegalStateException("Could not serialize audit payload", e);
        }
    }

    private String sha256(byte[] content) {
        try {
            return java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(content));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> workerStatus(Map<String, Object> job, boolean retry) {
        return Map.of(
            "jobId", job.get("id"),
            "status", job.get("status"),
            "attempts", job.get("attempts"),
            "maxAttempts", job.get("maxAttempts"),
            "retry", retry);
    }

    private Map<String, Object> queryResult(UUID tenantUuid, UUID jobUuid) {
        try {
            Map<String, Object> row = jdbc.queryForMap("""
                SELECT id, tenant_id, job_id, asset_id, storage_key, media_type, size_bytes, sha256, metadata
                FROM processing_results WHERE tenant_id = ? AND job_id = ?
                """, tenantUuid, jobUuid);
            return Map.of(
                "id", row.get("id").toString(),
                "tenantId", row.get("tenant_id").toString(),
                "jobId", row.get("job_id").toString(),
                "assetId", row.get("asset_id").toString(),
                "storageKey", row.get("storage_key"),
                "mediaType", row.get("media_type"),
                "sizeBytes", row.get("size_bytes"),
                "sha256", row.get("sha256").toString().trim(),
                "metadata", row.get("metadata") == null ? Map.of() : row.get("metadata").toString());
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            throw new IllegalArgumentException("Result not found");
        }
    }

    private Map<String, Object> publicResult(Map<String, Object> result) {
        Map<String, Object> response = new java.util.LinkedHashMap<>(result);
        response.remove("storageKey");
        return Map.copyOf(response);
    }

    public record WorkerSource(byte[] content, String mediaType, String sha256) {}

    private void audit(String tenantId, String actor, String action, String entityType,
                       String entityId, Map<String, Object> payload) {
        Object auditPayload = auditJsonParameter(payload);
        jdbc.update("""
            INSERT INTO audit_logs
            (tenant_id, actor, action, entity_type, entity_id, payload)
            VALUES (?, ?, ?, ?, ?, ?)
            """, UUID.fromString(tenantId), actor, action, entityType,
            UUID.fromString(entityId), auditPayload);
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not encode processing event as JSON", e);
        }
    }

    private Object jsonParameter(String value) {
        try {
            String database = jdbc.execute(Connection::getMetaData).getDatabaseProductName();
            if (!database.contains("PostgreSQL")) return value;
            PGobject jsonb = new PGobject();
            jsonb.setType("jsonb");
            jsonb.setValue(value);
            return jsonb;
        } catch (Exception e) {
            throw new IllegalStateException("Could not prepare JSON database value", e);
        }
    }

    private void setTenantContext(String tenantId) {
        try {
            String database = jdbc.execute(Connection::getMetaData).getDatabaseProductName();
            if (database.contains("PostgreSQL")) {
                jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenantId);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Could not establish tenant database context", e);
        }
    }
}
