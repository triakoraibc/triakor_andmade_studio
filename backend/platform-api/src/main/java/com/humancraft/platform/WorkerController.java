package com.humancraft.platform;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/worker/v1/jobs")
public class WorkerController {
    private final ProcessingService processing;
    private final String sharedToken;

    public WorkerController(
            ProcessingService processing,
            @Value("${worker.shared-token:}") String sharedToken) {
        this.processing = processing;
        this.sharedToken = sharedToken;
    }

    @PostMapping("/{jobId}/started")
    public ResponseEntity<Map<String, Object>> started(
            @PathVariable String jobId,
            @RequestHeader("X-Tenant-ID") String tenantId,
            @RequestHeader(value = "X-Worker-Token", required = false) String token,
            @RequestBody StartRequest request) {
        ResponseEntity<Map<String, Object>> denied = authorize(token);
        if (denied != null) return denied;
        try {
            return ResponseEntity.ok(processing.beginWorkerAttempt(
                tenantId, jobId, request.assetId(), request.correlationId(), request.workerId()));
        } catch (SecurityException e) {
            return error(HttpStatus.FORBIDDEN, "JOB_FORBIDDEN", e.getMessage());
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            return error(HttpStatus.NOT_FOUND, "JOB_NOT_FOUND", "Processing job was not found");
        } catch (IllegalArgumentException | IllegalStateException e) {
            return error(HttpStatus.CONFLICT, "JOB_STATE_INVALID", e.getMessage());
        }
    }

    @GetMapping("/{jobId}/source")
    public ResponseEntity<byte[]> source(
            @PathVariable String jobId,
            @RequestHeader("X-Tenant-ID") String tenantId,
            @RequestHeader(value = "X-Worker-Token", required = false) String token) {
        ResponseEntity<Map<String, Object>> denied = authorize(token);
        if (denied != null) {
            return ResponseEntity.status(denied.getStatusCode()).build();
        }
        try {
            ProcessingService.WorkerSource source = processing.getWorkerSource(tenantId, jobId);
            return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(source.mediaType()))
                .header("X-Asset-Sha256", source.sha256())
                .body(source.content());
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (org.springframework.dao.EmptyResultDataAccessException | IllegalArgumentException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).build();
        }
    }

    @PostMapping(path = "/{jobId}/complete", consumes = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<Map<String, Object>> complete(
            @PathVariable String jobId,
            @RequestHeader("X-Tenant-ID") String tenantId,
            @RequestHeader(value = "X-Worker-Token", required = false) String token,
            @RequestHeader("X-Result-Sha256") String sha256,
            @RequestHeader(HttpHeaders.CONTENT_TYPE) String contentType,
            @RequestBody byte[] content) {
        ResponseEntity<Map<String, Object>> denied = authorize(token);
        if (denied != null) return denied;
        try {
            return ResponseEntity.ok(processing.completeFromWorker(tenantId, jobId, content, contentType, sha256));
        } catch (SecurityException e) {
            return error(HttpStatus.FORBIDDEN, "JOB_FORBIDDEN", e.getMessage());
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            return error(HttpStatus.NOT_FOUND, "JOB_NOT_FOUND", "Processing job was not found");
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "RESULT_INVALID", e.getMessage());
        } catch (IllegalStateException e) {
            return error(HttpStatus.CONFLICT, "JOB_STATE_INVALID", e.getMessage());
        }
    }

    @PostMapping("/{jobId}/failure")
    public ResponseEntity<Map<String, Object>> failed(
            @PathVariable String jobId,
            @RequestHeader("X-Tenant-ID") String tenantId,
            @RequestHeader(value = "X-Worker-Token", required = false) String token,
            @RequestBody FailureRequest request) {
        ResponseEntity<Map<String, Object>> denied = authorize(token);
        if (denied != null) return denied;
        try {
            return ResponseEntity.ok(processing.failFromWorker(
                tenantId, jobId, request.code(), request.message(), request.retryable()));
        } catch (SecurityException e) {
            return error(HttpStatus.FORBIDDEN, "JOB_FORBIDDEN", e.getMessage());
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            return error(HttpStatus.NOT_FOUND, "JOB_NOT_FOUND", "Processing job was not found");
        } catch (IllegalArgumentException | IllegalStateException e) {
            return error(HttpStatus.CONFLICT, "JOB_STATE_INVALID", e.getMessage());
        }
    }

    private ResponseEntity<Map<String, Object>> authorize(String token) {
        if (sharedToken.getBytes(StandardCharsets.UTF_8).length < 32) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "WORKER_AUTH_UNCONFIGURED",
                "Worker callback authentication is not configured");
        }
        if (token == null || !MessageDigest.isEqual(
                sharedToken.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            return error(HttpStatus.UNAUTHORIZED, "WORKER_UNAUTHORIZED", "Worker credential is invalid");
        }
        return null;
    }

    private ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of(
            "code", code,
            "message", message,
            "retryable", status.is5xxServerError()));
    }

    public record StartRequest(String assetId, String correlationId, String workerId) {}
    public record FailureRequest(String code, String message, boolean retryable) {}
}
