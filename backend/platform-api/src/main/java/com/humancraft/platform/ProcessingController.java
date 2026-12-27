package com.humancraft.platform;

import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/jobs")
public class ProcessingController {
    private final ProcessingService processing;
    private final TenantAuthorization tenantAuthorization;

    public ProcessingController(ProcessingService processing, TenantAuthorization tenantAuthorization) {
        this.processing = processing;
        this.tenantAuthorization = tenantAuthorization;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> submit(
            @RequestHeader("X-Tenant-ID") String tenantId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestHeader(value = "X-Correlation-ID", required = false) String correlationId,
            @RequestBody Map<String, Object> body) {
        try {
            tenantAuthorization.requireMembership(tenantId);
            Map<String, Object> job = processing.submit(
                tenantId,
                String.valueOf(body.get("assetId")),
                idempotencyKey,
                correlationId,
                String.valueOf(body.getOrDefault("operation", "test.grayscale"))
            );
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(job);
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "code", "TENANT_FORBIDDEN",
                "message", "Authenticated principal is not authorized for this tenant",
                "retryable", false
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of(
                "code", "JOB_INVALID",
                "message", e.getMessage(),
                "retryable", false
            ));
        }
    }

    @GetMapping("/{jobId}")
    public ResponseEntity<Map<String, Object>> get(
            @RequestHeader("X-Tenant-ID") String tenantId,
            @PathVariable String jobId) {
        try {
            tenantAuthorization.requireMembership(tenantId);
            return ResponseEntity.ok(processing.getJob(tenantId, jobId));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "code", "TENANT_FORBIDDEN",
                "message", "Authenticated principal is not authorized for this tenant",
                "retryable", false
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                "code", "JOB_NOT_FOUND",
                "message", "Processing job was not found",
                "retryable", false
            ));
        }
    }

    @GetMapping("/{jobId}/result")
    public ResponseEntity<Map<String, Object>> result(
            @RequestHeader("X-Tenant-ID") String tenantId,
            @PathVariable String jobId) {
        try {
            tenantAuthorization.requireMembership(tenantId);
            return ResponseEntity.ok(processing.getResult(tenantId, jobId));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "code", "TENANT_FORBIDDEN",
                "message", "Authenticated principal is not authorized for this tenant",
                "retryable", false
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                "code", "RESULT_NOT_FOUND",
                "message", "Processing result was not found",
                "retryable", false
            ));
        }
    }

    @GetMapping("/{jobId}/result/download-grant")
    public ResponseEntity<Map<String, Object>> resultDownloadGrant(
            @RequestHeader("X-Tenant-ID") String tenantId,
            @PathVariable String jobId) {
        try {
            tenantAuthorization.requireMembership(tenantId);
            return ResponseEntity.ok(Map.of(
                "grant", processing.createResultDownloadAuthorization(tenantId, jobId),
                "expiresInSeconds", AssetService.DOWNLOAD_GRANT_TTL_SECONDS));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "code", "TENANT_FORBIDDEN",
                "message", "Authenticated principal is not authorized for this tenant",
                "retryable", false
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                "code", "RESULT_NOT_FOUND",
                "message", "Processing result was not found",
                "retryable", false
            ));
        }
    }

    @GetMapping("/{jobId}/result/download")
    public ResponseEntity<byte[]> downloadResult(
            @RequestHeader("X-Tenant-ID") String tenantId,
            @PathVariable String jobId,
            @RequestHeader("X-Download-Grant") String authorization) {
        try {
            tenantAuthorization.requireMembership(tenantId);
            return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"result.bin\"")
                .body(processing.downloadResult(tenantId, jobId, authorization));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.notFound().build();
        }
    }

    @DeleteMapping("/{jobId}")
    public ResponseEntity<Void> cancel(
            @RequestHeader("X-Tenant-ID") String tenantId,
            @PathVariable String jobId) {
        try {
            tenantAuthorization.requireMembership(tenantId);
            processing.cancel(tenantId, jobId);
            return ResponseEntity.noContent().build();
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).build();
        }
    }
}
