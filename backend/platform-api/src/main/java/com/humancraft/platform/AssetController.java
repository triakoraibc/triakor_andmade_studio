package com.humancraft.platform;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/assets")
public class AssetController {
    private final AssetService assets;
    private final TenantAuthorization tenantAuthorization;

    public AssetController(AssetService assets, TenantAuthorization tenantAuthorization) {
        this.assets = assets;
        this.tenantAuthorization = tenantAuthorization;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> register(
            @RequestHeader("X-Tenant-ID") String tenantId,
            @RequestParam("file") MultipartFile file) {
        try {
            tenantAuthorization.requireMembership(tenantId);
            return ResponseEntity.status(HttpStatus.CREATED).body(publicAsset(assets.register(tenantId, file)));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "code", "TENANT_FORBIDDEN",
                "message", "Authenticated principal is not authorized for this tenant",
                "retryable", false
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(
                "code", "INVALID_ASSET",
                "message", e.getMessage(),
                "retryable", false
            ));
        }
    }

    @GetMapping("/download")
    public ResponseEntity<byte[]> download(
            @RequestHeader("X-Tenant-ID") String tenantId,
            @RequestParam("assetId") String assetId,
            @RequestHeader("X-Download-Grant") String authorization) {
        try {
            tenantAuthorization.requireMembership(tenantId);
            return ResponseEntity.ok(assets.download(tenantId, assetId, authorization));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
    }

    @GetMapping("/{assetId}/download-grant")
    public ResponseEntity<Map<String, Object>> downloadGrant(
            @RequestHeader("X-Tenant-ID") String tenantId,
            @PathVariable String assetId) {
        try {
            tenantAuthorization.requireMembership(tenantId);
            return ResponseEntity.ok(Map.of(
                "grant", assets.createDownloadAuthorization(tenantId, assetId),
                "expiresInSeconds", AssetService.DOWNLOAD_GRANT_TTL_SECONDS));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "code", "TENANT_FORBIDDEN",
                "message", "Authenticated principal is not authorized for this tenant",
                "retryable", false
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                "code", "ASSET_NOT_FOUND",
                "message", "Asset was not found",
                "retryable", false
            ));
        }
    }

    private Map<String, Object> publicAsset(Map<String, Object> asset) {
        Map<String, Object> response = new LinkedHashMap<>();
        for (String field : List.of(
                "id", "tenantId", "originalName", "mediaType", "sizeBytes", "sha256", "status")) {
            if (asset.get(field) != null) response.put(field, asset.get(field));
        }
        return Map.copyOf(response);
    }
}
