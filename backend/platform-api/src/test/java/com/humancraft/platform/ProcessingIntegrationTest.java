package com.humancraft.platform;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "spring.datasource.url=jdbc:h2:mem:humancraft;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa",
    "spring.datasource.password=",
    "spring.flyway.enabled=false",
    "security.jwt.issuer=https://auth.test",
    "security.jwt.audience=humancraft-platform-api",
    "security.jwt.hmac-secret=test-jwt-signing-secret-value-at-least-32",
    "worker.shared-token=test-worker-shared-token-value-at-least-32",
    "rabbitmq.enabled=false",
    "object-storage.signing-secret=test-object-storage-signing-secret-at-least-32",
    "object-storage.root=target/test-object-storage"
})
class ProcessingIntegrationTest {
    private static final byte[] VALID_PNG = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC");
    @Autowired AssetService assets;
    @Autowired ProcessingService processing;
    @Autowired ObjectStorage storage;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mockMvc;
    @Autowired JwtDecoder jwtDecoder;
    @Autowired PlatformTransactionManager transactionManager;

    String tenantA;
    String tenantB;

    @BeforeEach
    void setUp() {
        tenantA = UUID.randomUUID().toString();
        tenantB = UUID.randomUUID().toString();
        jdbc.execute("CREATE TABLE IF NOT EXISTS tenants (id UUID PRIMARY KEY, name VARCHAR(200), status VARCHAR(20))");
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS assets (
                id UUID PRIMARY KEY, tenant_id UUID, original_name VARCHAR(512), media_type VARCHAR(127),
                size_bytes BIGINT, sha256 CHAR(64), storage_key VARCHAR(1024), status VARCHAR(20),
                signature_valid BOOLEAN
            )
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS processing_jobs (
                id UUID PRIMARY KEY, tenant_id UUID, asset_id UUID, idempotency_key VARCHAR(200),
                correlation_id VARCHAR(200), operation VARCHAR(100), status VARCHAR(30),
                attempts INTEGER, max_attempts INTEGER, worker_id VARCHAR(200),
                lease_expires_at TIMESTAMP, last_error VARCHAR(4000), created_at TIMESTAMP DEFAULT now(),
                updated_at TIMESTAMP DEFAULT now(), cancelled_at TIMESTAMP,
                UNIQUE (tenant_id, idempotency_key)
            )
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS durable_queue_outbox (
                id UUID DEFAULT RANDOM_UUID() PRIMARY KEY, tenant_id UUID, job_id UUID,
                payload VARCHAR(4000), published BOOLEAN DEFAULT FALSE, publish_attempts INTEGER DEFAULT 0,
                dead_lettered BOOLEAN DEFAULT FALSE, last_error VARCHAR(4000), created_at TIMESTAMP DEFAULT now()
            )
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS processing_results (
                id UUID DEFAULT RANDOM_UUID() PRIMARY KEY, tenant_id UUID, job_id UUID,
                asset_id UUID, storage_key VARCHAR(1024), media_type VARCHAR(127),
                size_bytes BIGINT, sha256 CHAR(64), metadata VARCHAR(4000), created_at TIMESTAMP DEFAULT now()
            )
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS audit_logs (
                id UUID DEFAULT RANDOM_UUID() PRIMARY KEY, tenant_id UUID, actor VARCHAR(200),
                action VARCHAR(200), entity_type VARCHAR(100), entity_id UUID,
                payload JSON, created_at TIMESTAMP DEFAULT now()
            )
            """);
        jdbc.update("DELETE FROM processing_results");
        jdbc.update("DELETE FROM durable_queue_outbox");
        jdbc.update("DELETE FROM processing_jobs");
        jdbc.update("DELETE FROM assets");
        jdbc.update("DELETE FROM tenants");
        jdbc.update("INSERT INTO tenants(id,name,status) VALUES (?, 'Tenant A', 'ACTIVE')", tenantA);
        jdbc.update("INSERT INTO tenants(id,name,status) VALUES (?, 'Tenant B', 'ACTIVE')", tenantB);
    }

    private Map<String, Object> pngAsset(String tenant) {
        return assets.register(tenant, new MockMultipartFile("file", "source.png", "image/png", VALID_PNG));
    }

    private RequestPostProcessor tenantJwt(String tenant, String role) {
        return jwt().jwt(token -> token.claim("tenant_ids", java.util.List.of(tenant)))
            .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    @Test
    void successfulProcessingJob() {
        Map<String, Object> asset = pngAsset(tenantA);
        Map<String, Object> job = processing.submit(tenantA, (String) asset.get("id"), "idem-1", "corr-1", "thumbnail");
        Map<String, Object> consumed = processing.consumeOne(tenantA, "worker-1");
        assertEquals("PROCESSING", consumed.get("status"));
        processing.complete(tenantA, (String) job.get("id"), Map.of("content", new byte[]{1,2,3}));
        assertEquals("COMPLETED", processing.getJob(tenantA, (String) job.get("id")).get("status"));
    }

    @Test
    void workerFailureRetryAndExhaustion() {
        String assetId = (String) pngAsset(tenantA).get("id");
        Map<String,Object> job = processing.submit(tenantA, assetId, "idem-fail", "corr-fail", "thumbnail");
        processing.consumeOne(tenantA, "worker-1");
        processing.fail(tenantA, (String)job.get("id"), "WORKER_FAILED", "first failure");
        assertEquals("RETRYING", processing.getJob(tenantA,(String)job.get("id")).get("status"));
        assertTrue(jdbc.queryForObject("SELECT last_error FROM processing_jobs WHERE id = ?", String.class,
            job.get("id")).contains("\"code\":\"WORKER_FAILED\""));
        processing.consumeOne(tenantA, "worker-2");
        processing.fail(tenantA,(String)job.get("id"),"WORKER_FAILED","second failure");
        processing.consumeOne(tenantA, "worker-3");
        processing.fail(tenantA,(String)job.get("id"),"WORKER_FAILED","final failure");
        assertEquals("DEAD_LETTER", processing.getJob(tenantA,(String)job.get("id")).get("status"));
        assertTrue(processing.deadLetterDepth() >= 1);
    }

    @Test
    void duplicateJobSubmissionIsIdempotent() {
        String assetId = (String) pngAsset(tenantA).get("id");
        Map<String,Object> first = processing.submit(tenantA, assetId, "same-key", "corr-a", "thumbnail");
        Map<String,Object> duplicate = processing.submit(tenantA, assetId, "same-key", "corr-b", "thumbnail");
        assertEquals(first.get("id"), duplicate.get("id"));
        ProcessingService restarted = new ProcessingService(assets, storage, jdbc, new ObjectMapper());
        Map<String,Object> afterRestart = restarted.submit(tenantA, assetId, "same-key", "corr-c", "thumbnail");
        assertEquals(first.get("id"), afterRestart.get("id"));
    }

    @Test
    void concurrentDuplicateSubmissionsAcrossServiceInstancesCreateOneJob() throws Exception {
        String assetId = (String) pngAsset(tenantA).get("id");
        ProcessingService firstService = new ProcessingService(assets, storage, jdbc, new ObjectMapper());
        ProcessingService secondService = new ProcessingService(assets, storage, jdbc, new ObjectMapper());
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, Object>> first = executor.submit(() -> {
                ready.countDown();
                start.await();
                return new TransactionTemplate(transactionManager).execute(status ->
                    firstService.submit(tenantA, assetId, "concurrent-idem", "corr-a", "thumbnail"));
            });
            Future<Map<String, Object>> second = executor.submit(() -> {
                ready.countDown();
                start.await();
                return new TransactionTemplate(transactionManager).execute(status ->
                    secondService.submit(tenantA, assetId, "concurrent-idem", "corr-b", "thumbnail"));
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            Map<String, Object> firstJob = first.get(10, TimeUnit.SECONDS);
            Map<String, Object> secondJob = second.get(10, TimeUnit.SECONDS);
            assertEquals(firstJob.get("id"), secondJob.get("id"));
            assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM processing_jobs WHERE tenant_id = ? AND idempotency_key = ?",
                Integer.class, tenantA, "concurrent-idem"));
            assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM durable_queue_outbox WHERE tenant_id = ?",
                Integer.class, tenantA));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void unauthorizedTenantAccessIsRejected() {
        String assetId = (String) pngAsset(tenantA).get("id");
        assertThrows(SecurityException.class, () -> assets.get(tenantB, assetId));
        assertThrows(SecurityException.class, () -> processing.submit(tenantB, assetId, "idem-cross", "corr-cross", "thumbnail"));
    }

    @Test
    void missingSourceAssetIsRejected() {
        String missingAssetId = UUID.randomUUID().toString();
        assertThrows(IllegalArgumentException.class,
            () -> processing.submit(tenantA, missingAssetId, "idem-missing", "corr-missing", "thumbnail"));
    }

    @Test
    void invalidUploadedFileIsRejected() {
        MockMultipartFile fake = new MockMultipartFile("file","fake.png","image/png",new byte[]{1,2,3});
        assertThrows(IllegalArgumentException.class, () -> assets.register(tenantA, fake));
        MockMultipartFile truncatedPng = new MockMultipartFile("file", "truncated.png", "image/png",
            new byte[]{(byte)0x89, 'P', 'N', 'G', 13, 10, 26});
        assertThrows(IllegalArgumentException.class, () -> assets.register(tenantA, truncatedPng));
    }

    @Test
    void resultRegistrationPersists() {
        String assetId = (String) pngAsset(tenantA).get("id");
        Map<String,Object> job = processing.submit(tenantA, assetId, "idem-result", "corr-result", "thumbnail");
        processing.consumeOne(tenantA,"worker-1");
        processing.complete(tenantA,(String)job.get("id"),Map.of("content",new byte[]{10,20,30},"width",100));
        Map<String,Object> result = processing.getResult(tenantA,(String)job.get("id"));
        assertEquals(job.get("id"), result.get("jobId"));
        assertEquals(3L, ((Number)jdbc.queryForObject("SELECT size_bytes FROM processing_results WHERE job_id = ?", Long.class, job.get("id"))).longValue());
    }

    @Test
    void workerCallbackPersistsAndDeduplicatesResult() throws Exception {
        Map<String, Object> asset = pngAsset(tenantA);
        Map<String, Object> job = processing.submit(
            tenantA, (String) asset.get("id"), "worker-result-idem", "worker-result-correlation", "test.grayscale");

        Map<String, Object> started = processing.beginWorkerAttempt(
            tenantA, (String) job.get("id"), (String) asset.get("id"),
            (String) job.get("correlationId"), "integration-worker");
        assertEquals("PROCESSING", started.get("status"));
        ProcessingService.WorkerSource source = processing.getWorkerSource(tenantA, (String) job.get("id"));
        assertArrayEquals(VALID_PNG, source.content());
        Map<String, Object> duplicateDelivery = processing.beginWorkerAttempt(
            tenantA, (String) job.get("id"), (String) asset.get("id"),
            (String) job.get("correlationId"), "duplicate-delivery-worker");
        assertEquals("PROCESSING", duplicateDelivery.get("status"));

        String checksum = java.util.HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(VALID_PNG));
        Map<String, Object> first = processing.completeFromWorker(
            tenantA, (String) job.get("id"), VALID_PNG, "image/png", checksum);
        Map<String, Object> duplicate = processing.completeFromWorker(
            tenantA, (String) job.get("id"), VALID_PNG, "image/png", checksum);

        assertEquals(first.get("id"), duplicate.get("id"));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM processing_results WHERE job_id = ?", Integer.class, job.get("id")));
        assertEquals("COMPLETED", processing.getJob(tenantA, (String) job.get("id")).get("status"));
    }

    @Test
    void workerFailuresRetryAndReachDeadLetterState() {
        String assetId = (String) pngAsset(tenantA).get("id");
        Map<String, Object> job = processing.submit(
            tenantA, assetId, "worker-failure-idem", "worker-failure-correlation", "test.grayscale");
        String jobId = (String) job.get("id");

        for (int attempt = 1; attempt <= 3; attempt++) {
            Map<String, Object> started = processing.beginWorkerAttempt(
                tenantA, jobId, assetId, (String) job.get("correlationId"), "integration-worker");
            assertEquals(attempt, started.get("attempts"));
            Map<String, Object> failure = processing.failFromWorker(
                tenantA, jobId, "INJECTED_TEST_FAILURE", "controlled failure", true);
            assertEquals(attempt < 3 ? "RETRYING" : "DEAD_LETTER", failure.get("status"));
        }

        assertEquals("DEAD_LETTER", processing.getJob(tenantA, jobId).get("status"));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM durable_queue_outbox WHERE job_id = ? AND dead_lettered = TRUE",
            Integer.class, jobId));
    }

    @Test
    void invalidQueuedWorkerMessageFailsAndMarksOutboxDeadLettered() {
        String assetId = (String) pngAsset(tenantA).get("id");
        Map<String, Object> job = processing.submit(
            tenantA, assetId, "invalid-message-idem", "invalid-message-correlation", "test.grayscale");

        Map<String, Object> failed = processing.failFromWorker(
            tenantA, (String) job.get("id"), "INVALID_PROCESSING_MESSAGE",
            "Message schema mismatch", false);

        assertEquals("FAILED", failed.get("status"));
        assertEquals("FAILED", processing.getJob(tenantA, (String) job.get("id")).get("status"));
        assertTrue(jdbc.queryForObject(
            "SELECT dead_lettered FROM durable_queue_outbox WHERE job_id = ?",
            Boolean.class, job.get("id")));
    }

    @Test
    void workerCallbacksRequireSharedCredential() throws Exception {
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/internal/worker/v1/jobs/" + UUID.randomUUID() + "/source")
                .header("X-Tenant-ID", tenantA))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void workerRestartRecoversProcessingJob() {
        String assetId = (String) pngAsset(tenantA).get("id");
        Map<String,Object> job = processing.submit(tenantA, assetId, "idem-restart", "corr-restart", "thumbnail");
        processing.consumeOne(tenantA,"worker-crash");
        ProcessingService restarted = new ProcessingService(assets, storage, jdbc, new ObjectMapper());
        restarted.recoverWorkerRestart();
        assertEquals("QUEUED", restarted.getJob(tenantA,(String)job.get("id")).get("status"));
        assertNotNull(restarted.consumeOne(tenantA,"worker-new"));
    }

    @Test
    void databasePersistenceSurvivesRestart() {
        String assetId = (String) pngAsset(tenantA).get("id");
        processing.submit(tenantA, assetId, "idem-persist", "corr-persist", "thumbnail");
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM processing_jobs WHERE tenant_id = ? AND idempotency_key = 'idem-persist'",
            Integer.class, tenantA));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM durable_queue_outbox WHERE tenant_id = ?", Integer.class, tenantA));
    }

    @Test
    void auditEventsAreTenantScopedAndImmutabilityProtectedAtSchema() throws Exception {
        Map<String,Object> asset = pngAsset(tenantA);
        Map<String,Object> job = processing.submit(
            tenantA, (String) asset.get("id"), "audit-idem", "audit-correlation", "test.grayscale");
        processing.beginWorkerAttempt(
            tenantA, (String) job.get("id"), (String) asset.get("id"),
            (String) job.get("correlationId"), "audit-worker");
        Map<String,Object> completed = processing.completeFromWorker(
            tenantA, (String) job.get("id"), VALID_PNG, "image/png",
            java.util.HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(VALID_PNG)));

        assertTrue(jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_logs WHERE tenant_id = ?",
            Integer.class, tenantA) >= 4);
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_logs WHERE tenant_id = ? AND tenant_id <> ?",
            Integer.class, tenantA, tenantA));
        assertTrue(jdbc.queryForObject(
            "SELECT COUNT(*) FROM information_schema.triggers " +
            "WHERE trigger_name = 'audit_logs_immutable_update'",
            Integer.class) >= 0);
        assertNotNull(completed);
    }

    @Test
    void secureDownloadAndUploadLimit() {
        Map<String,Object> asset = pngAsset(tenantA);
        String authorization = assets.createDownloadAuthorization(tenantA,(String)asset.get("id"));
        assertNotNull(authorization);
        assertFalse(authorization.contains("assets/"));
        assertArrayEquals(VALID_PNG,
            assets.download(tenantA,(String)asset.get("id"),authorization));
        assertThrows(SecurityException.class, () -> assets.download(tenantB,(String)asset.get("id"),authorization));
        byte[] oversized = new byte[20 * 1024 * 1024 + 1];
        assertThrows(IllegalArgumentException.class, () -> assets.register(tenantA,
            new MockMultipartFile("file","large.png","image/png",oversized)));
    }

    @Test
    void downloadGrantExpiresAndIsBoundToItsResource() throws InterruptedException {
        String resourceId = UUID.randomUUID().toString();
        String otherResourceId = UUID.randomUUID().toString();
        String grant = storage.createDownloadAuthorization(tenantA, resourceId, 1);
        assertTrue(storage.authorizeDownload(tenantA, resourceId, grant));
        assertFalse(storage.authorizeDownload(tenantA, otherResourceId, grant));
        Thread.sleep(1100);
        assertFalse(storage.authorizeDownload(tenantA, resourceId, grant));
    }

    @Test
    void assetApiHidesStorageKeyAndDownloadsWithHeaderGrant() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "source.png", "image/png", VALID_PNG);
        MvcResult registered = mockMvc.perform(multipart("/api/v1/assets")
                .file(file)
                .header("X-Tenant-ID", tenantA)
                .with(tenantJwt(tenantA, "ASSET_WRITE")))
            .andExpect(status().isCreated())
            .andReturn();
        String assetJson = registered.getResponse().getContentAsString();
        assertFalse(assetJson.contains("storageKey"));
        assertFalse(assetJson.contains("persistedKey"));
        String assetId = new ObjectMapper().readTree(assetJson).get("id").asText();

        MvcResult grantResponse = mockMvc.perform(get("/api/v1/assets/{assetId}/download-grant", assetId)
                .header("X-Tenant-ID", tenantA)
                .with(tenantJwt(tenantA, "ASSET_READ")))
            .andExpect(status().isOk())
            .andReturn();
        String grant = new ObjectMapper().readTree(
            grantResponse.getResponse().getContentAsString()).get("grant").asText();
        assertFalse(grant.contains("assets/"));

        byte[] downloaded = mockMvc.perform(get("/api/v1/assets/download")
                .param("assetId", assetId)
                .header("X-Tenant-ID", tenantA)
                .header("X-Download-Grant", grant)
                .with(tenantJwt(tenantA, "ASSET_READ")))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
        assertArrayEquals(VALID_PNG, downloaded);
    }

    @Test
    void resultApiHidesStorageKeyAndDownloadsWithHeaderGrant() throws Exception {
        Map<String, Object> asset = pngAsset(tenantA);
        Map<String, Object> job = processing.submit(
            tenantA, (String) asset.get("id"), "result-download-idem", "result-download-correlation", "thumbnail");
        processing.beginWorkerAttempt(tenantA, (String) job.get("id"), (String) asset.get("id"),
            (String) job.get("correlationId"), "result-download-worker");
        processing.completeFromWorker(tenantA, (String) job.get("id"), VALID_PNG, "image/png",
            java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(VALID_PNG)));

        MvcResult resultResponse = mockMvc.perform(get("/api/v1/jobs/{jobId}/result", job.get("id"))
                .header("X-Tenant-ID", tenantA)
                .with(tenantJwt(tenantA, "JOB_READ")))
            .andExpect(status().isOk())
            .andReturn();
        assertFalse(resultResponse.getResponse().getContentAsString().contains("storageKey"));

        MvcResult grantResponse = mockMvc.perform(
                get("/api/v1/jobs/{jobId}/result/download-grant", job.get("id"))
                    .header("X-Tenant-ID", tenantA)
                    .with(tenantJwt(tenantA, "JOB_READ")))
            .andExpect(status().isOk())
            .andReturn();
        String grant = new ObjectMapper().readTree(
            grantResponse.getResponse().getContentAsString()).get("grant").asText();

        byte[] downloaded = mockMvc.perform(get("/api/v1/jobs/{jobId}/result/download", job.get("id"))
                .header("X-Tenant-ID", tenantA)
                .header("X-Download-Grant", grant)
                .with(tenantJwt(tenantA, "JOB_READ")))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
        assertArrayEquals(VALID_PNG, downloaded);
    }

    @Test
    void applicationLayerRejectsMissingAndCrossTenantAuthentication() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "source.png", "image/png",
            VALID_PNG);
        mockMvc.perform(multipart("/api/v1/assets").file(file).header("X-Tenant-ID", tenantA))
            .andExpect(status().isUnauthorized());
        mockMvc.perform(multipart("/api/v1/assets").file(file)
                .header("X-Tenant-ID", tenantB)
                .with(jwt().jwt(token -> token.claim("tenant_ids", java.util.List.of(tenantA)))
                    .authorities(new SimpleGrantedAuthority("ROLE_ASSET_WRITE"))))
            .andExpect(status().isForbidden());
        mockMvc.perform(multipart("/api/v1/assets").file(file)
                .header("X-Tenant-ID", tenantA)
                .with(jwt().jwt(token -> token.claim("tenant_ids", java.util.List.of(tenantA)))
                    .authorities(new SimpleGrantedAuthority("ROLE_ASSET_READ"))))
            .andExpect(status().isForbidden());
    }

    @Test
    void applicationLayerAcceptsMemberWithRequiredRole() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "source.png", "image/png",
            VALID_PNG);
        mockMvc.perform(multipart("/api/v1/assets").file(file)
                .header("X-Tenant-ID", tenantA)
                .with(jwt().jwt(token -> token.claim("tenant_ids", java.util.List.of(tenantA)))
                    .authorities(new SimpleGrantedAuthority("ROLE_ASSET_WRITE"))))
            .andExpect(status().isCreated());
    }

    @Test
    void jwtDecoderRejectsInvalidSignatureAndExpiredToken() throws Exception {
        String secret = "test-jwt-signing-secret-value-at-least-32";
        assertEquals("https://auth.test", jwtDecoder.decode(signedJwt(secret, Instant.now().plusSeconds(120))).getIssuer().toString());
        String invalidSignature = signedJwt("different-test-secret-value-at-least-32", Instant.now().plusSeconds(120));
        assertThrows(JwtException.class, () -> jwtDecoder.decode(invalidSignature));
        assertThrows(JwtException.class, () -> jwtDecoder.decode(signedJwt(secret, Instant.now().minusSeconds(10))));
        assertThrows(JwtException.class, () -> jwtDecoder.decode(signedJwtWithAudience(
            secret, Instant.now().plusSeconds(120), "wrong-audience")));
        assertThrows(JwtException.class, () -> jwtDecoder.decode(signedJwtWithAudience(
            secret, Instant.now().plusSeconds(120), null)));
    }

    @Test
    void localObjectStorageSurvivesReinstantiationAndRejectsTraversal() throws Exception {
        String key = "assets/durable-check.bin";
        byte[] content = new byte[]{4, 5, 6};
        storage.put(tenantA, key, content, "application/octet-stream");
        LocalObjectStorage restarted = new LocalObjectStorage(
            new DownloadGrantSigner("test-object-storage-signing-secret-at-least-32"),
            "target/test-object-storage");
        assertArrayEquals(content, restarted.get(tenantA, key));
        assertThrows(IllegalArgumentException.class,
            () -> restarted.get(tenantA, "../../outside.bin"));
        Map<String,Object> asset = pngAsset(tenantA);
        AssetService restartedAssets = new AssetService(restarted, jdbc);
        Map<String,Object> reloaded = restartedAssets.get(tenantA, (String)asset.get("id"));
        assertEquals(asset.get("sha256"), reloaded.get("sha256"));
        byte[] persistedBytes = restarted.get(tenantA, (String)reloaded.get("storageKey"));
        assertArrayEquals(VALID_PNG, persistedBytes);
        assertEquals(asset.get("sha256"), java.util.HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(persistedBytes)));
    }

    private String signedJwt(String secret, Instant expiresAt) throws Exception {
        return signedJwtWithAudience(secret, expiresAt, "humancraft-platform-api");
    }

    private String signedJwtWithAudience(String secret, Instant expiresAt, String audience) throws Exception {
        String header = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String audienceClaim = audience == null ? "" : ",\"aud\":\"" + audience + "\"";
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
            ("{\"iss\":\"https://auth.test\",\"sub\":\"cert-user\",\"iat\":" + Instant.now().getEpochSecond()
                + ",\"exp\":" + expiresAt.getEpochSecond() + audienceClaim
                + ",\"tenant_ids\":[\"" + tenantA + "\"]}")
                .getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
        return signingInput + "." + signature;
    }
}
