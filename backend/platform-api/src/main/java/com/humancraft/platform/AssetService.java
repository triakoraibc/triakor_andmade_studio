package com.humancraft.platform;

import java.nio.charset.StandardCharsets;
import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.sql.Connection;
import javax.imageio.ImageIO;
import javax.imageio.stream.ImageInputStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

@Service
public class AssetService {
    static final long MAX_UPLOAD_BYTES = 20 * 1024 * 1024;
    static final long DOWNLOAD_GRANT_TTL_SECONDS = 300;
    private final ObjectStorage storage;
    private final Map<String, Map<String, Object>> assets = new ConcurrentHashMap<>();
    private final JdbcTemplate jdbc;

    public AssetService(ObjectStorage storage, JdbcTemplate jdbc) {
        this.storage = storage;
        this.jdbc = jdbc;
    }

    private String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    @Transactional
    public Map<String, Object> register(String tenantId, MultipartFile file) {
        UUID tenantUuid = UUID.fromString(tenantId);
        setTenantContext(tenantId);
        if (file.getSize() <= 0) throw new IllegalArgumentException("Uploaded file is empty");
        if (file.getSize() > MAX_UPLOAD_BYTES) throw new IllegalArgumentException("Uploaded file exceeds 20 MB limit");
        try {
            byte[] bytes = file.getBytes();
            if (!hasValidSignature(bytes, file.getContentType())) {
                throw new IllegalArgumentException("File signature does not match the declared media type");
            }
            String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            String id = UUID.randomUUID().toString();
            String storageKey = "assets/" + id + "-" + UUID.randomUUID();
            storage.put(tenantId, storageKey, bytes, file.getContentType());
            Map<String, Object> asset = new ConcurrentHashMap<>();
            asset.put("id", id);
            asset.put("tenantId", tenantId);
            asset.put("originalName", file.getOriginalFilename());
            asset.put("mediaType", file.getContentType());
            asset.put("sizeBytes", bytes.length);
            asset.put("sha256", sha256);
            asset.put("storageKey", storageKey);
            asset.put("signatureValid", true);
            asset.put("status", "PRESERVED");
            assets.put(tenantId + ":" + id, asset);
            try {
                jdbc.update("""
                    INSERT INTO assets
                    (id, tenant_id, original_name, media_type, size_bytes, sha256, storage_key, status, signature_valid)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'PRESERVED', TRUE)
                    """,
                    UUID.fromString(id), tenantUuid, file.getOriginalFilename(), file.getContentType(),
                    (long) bytes.length, sha256, storageKey);
            } catch (RuntimeException e) {
                assets.remove(tenantId + ":" + id);
                try {
                    storage.remove(tenantId, storageKey);
                } catch (RuntimeException cleanupError) {
                    e.addSuppressed(cleanupError);
                }
                throw e;
            }
            audit(tenantId, "platform-api", "ASSET_REGISTERED", "ASSET", id,
                Map.of("sha256", sha256, "sizeBytes", bytes.length, "mediaType", file.getContentType()));
            return asset;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Could not register asset", e);
        }
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String tenantId, String assetId) {
        UUID tenantUuid = UUID.fromString(tenantId);
        UUID assetUuid = UUID.fromString(assetId);
        setTenantContext(tenantId);
        Map<String, Object> asset = assets.get(tenantId + ":" + assetId);
        if (asset == null) {
            try {
                asset = jdbc.queryForMap("""
                    SELECT id, tenant_id, original_name, media_type, size_bytes, sha256,
                           storage_key, signature_valid, status
                    FROM assets WHERE tenant_id = ? AND id = ?
                    """, tenantUuid, assetUuid);
                Map<String, Object> loaded = new ConcurrentHashMap<>();
                loaded.put("id", asset.get("id").toString());
                loaded.put("tenantId", asset.get("tenant_id").toString());
                loaded.put("originalName", asset.get("original_name"));
                loaded.put("mediaType", asset.get("media_type"));
                loaded.put("sizeBytes", asset.get("size_bytes"));
                loaded.put("sha256", asset.get("sha256").toString().trim());
                loaded.put("storageKey", asset.get("storage_key"));
                loaded.put("signatureValid", asset.get("signature_valid"));
                loaded.put("status", asset.get("status"));
                assets.put(tenantId + ":" + assetId, loaded);
                return Map.copyOf(loaded);
            } catch (org.springframework.dao.EmptyResultDataAccessException e) {
                boolean belongsToOtherTenant = !jdbc.query("""
                    SELECT id FROM assets WHERE id = ?
                    """, (rs, rowNum) -> rs.getString(1), assetUuid).isEmpty();
                if (belongsToOtherTenant) throw new SecurityException("Asset belongs to another tenant");
                throw new IllegalArgumentException("Asset not found");
            }
        }
        return Map.copyOf(asset);
    }

    @Transactional
    public byte[] download(String tenantId, String assetId, String authorization) {
        Map<String, Object> asset = get(tenantId, assetId);
        String storageKey = (String) asset.get("storageKey");
        if (!storage.authorizeDownload(tenantId, assetId, authorization)) throw new SecurityException("Unauthorized download");
        byte[] content = storage.get(tenantId, storageKey);
        if (content == null) throw new IllegalArgumentException("Source asset missing");
        String actualSha256 = sha256(content);
        if (!MessageDigest.isEqual(actualSha256.getBytes(StandardCharsets.US_ASCII),
                asset.get("sha256").toString().getBytes(StandardCharsets.US_ASCII))) {
            throw new IllegalStateException("Stored asset checksum does not match its registration");
        }
        audit(tenantId, "platform-api", "ASSET_DOWNLOADED", "ASSET", assetId,
            Map.of("sha256", asset.get("sha256"), "sizeBytes", content.length));
        return content;
    }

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

    private Object auditJsonParameter(Map<String, Object> value) {
        try {
            String serialized = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value);
            String database = jdbc.execute(Connection::getMetaData).getDatabaseProductName();
            if (!database.contains("PostgreSQL")) return serialized;
            org.postgresql.util.PGobject parameter = new org.postgresql.util.PGobject();
            parameter.setType("jsonb");
            parameter.setValue(serialized);
            return parameter;
        } catch (Exception e) {
            throw new IllegalStateException("Could not serialize audit payload", e);
        }
    }

    @Transactional
    public String createDownloadAuthorization(String tenantId, String assetId) {
        get(tenantId, assetId);
        String authorization = storage.createDownloadAuthorization(
            tenantId, assetId, DOWNLOAD_GRANT_TTL_SECONDS);
        audit(tenantId, "platform-api", "ASSET_DOWNLOAD_GRANT_CREATED", "ASSET", assetId,
            Map.of("expiresInSeconds", DOWNLOAD_GRANT_TTL_SECONDS));
        return authorization;
    }

    static boolean hasValidSignature(byte[] bytes, String mediaType) {
        if (bytes.length < 4) return false;
        int b0 = bytes[0] & 0xff, b1 = bytes[1] & 0xff, b2 = bytes[2] & 0xff, b3 = bytes[3] & 0xff;
        if ("image/png".equals(mediaType)) {
            byte[] signature = new byte[]{(byte)0x89, 'P', 'N', 'G', 13, 10, 26, 10};
            return bytes.length >= signature.length
                && java.util.Arrays.equals(signature, java.util.Arrays.copyOf(bytes, signature.length))
                && validImage(bytes, "png");
        }
        if ("image/jpeg".equals(mediaType) || "image/jpg".equals(mediaType)) {
            return b0 == 0xff && b1 == 0xd8 && b2 == 0xff && validImage(bytes, "jpeg");
        }
        if ("application/pdf".equals(mediaType)) {
            return bytes.length >= 5 && new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-");
        }
        return false;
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

    private static boolean validImage(byte[] bytes, String expectedFormat) {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (input == null) return false;
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return false;
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                return expectedFormat.equalsIgnoreCase(reader.getFormatName())
                    && width > 0 && height > 0 && (long) width * height <= 80_000_000L;
            } finally {
                reader.dispose();
            }
        } catch (Exception e) {
            return false;
        }
    }
}
