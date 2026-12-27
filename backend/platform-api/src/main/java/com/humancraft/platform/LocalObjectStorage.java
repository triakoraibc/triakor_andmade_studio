package com.humancraft.platform;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.security.MessageDigest;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class LocalObjectStorage implements ObjectStorage {
    private final Path root;
    private final String signingSecret;

    public LocalObjectStorage(
            @Value("${object-storage.signing-secret}") String signingSecret,
            @Value("${object-storage.root:./data/object-storage}") String root) {
        if (signingSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("OBJECT_STORAGE_SIGNING_SECRET must contain at least 32 UTF-8 bytes");
        }
        this.signingSecret = signingSecret;
        this.root = Path.of(root).toAbsolutePath().normalize();
    }

    @Override
    public String put(String tenantId, String key, byte[] content, String mediaType) {
        Path target = resolve(tenantId, key);
        try {
            Files.createDirectories(target.getParent());
            Path temporary = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
            try {
                Files.write(temporary, content);
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(temporary, target);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            return key;
        } catch (Exception e) {
            throw new IllegalStateException("Could not persist object", e);
        }
    }

    @Override
    public byte[] get(String tenantId, String key) {
        Path path = resolve(tenantId, key);
        try {
            return Files.isRegularFile(path) ? Files.readAllBytes(path) : null;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Could not read object", e);
        }
    }

    @Override
    public boolean exists(String tenantId, String key) {
        return Files.isRegularFile(resolve(tenantId, key));
    }

    @Override
    public void remove(String tenantId, String key) {
        try {
            Files.deleteIfExists(resolve(tenantId, key));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Could not remove object", e);
        }
    }

    @Override
    public String createDownloadAuthorization(String tenantId, String key, long ttlSeconds) {
        if (ttlSeconds <= 0 || ttlSeconds > 300) {
            throw new IllegalArgumentException("Download authorization TTL must be between 1 and 300 seconds");
        }
        long expires = System.currentTimeMillis() + ttlSeconds * 1000;
        String payload = tenantId + ":" + key + ":" + expires;
        return payload + ":" + sign(payload);
    }

    @Override
    public boolean authorizeDownload(String tenantId, String key, String authorization) {
        if (authorization == null) return false;
        int lastColon = authorization.lastIndexOf(':');
        if (lastColon < 0) return false;
        String payload = authorization.substring(0, lastColon);
        String suppliedSignature = authorization.substring(lastColon + 1);
        if (!MessageDigest.isEqual(sign(payload).getBytes(StandardCharsets.US_ASCII),
                suppliedSignature.getBytes(StandardCharsets.US_ASCII))) return false;
        String[] parts = payload.split(":", 4);
        if (parts.length != 3) return false;
        try {
            return parts[0].equals(tenantId) && parts[1].equals(key)
                && Long.parseLong(parts[2]) >= System.currentTimeMillis();
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Could not sign download authorization", e);
        }
    }

    @Override
    public Map<String, byte[]> snapshot() {
        Map<String, byte[]> snapshot = new HashMap<>();
        if (!Files.exists(root)) return Map.of();
        try (var files = Files.walk(root)) {
            files.filter(Files::isRegularFile).forEach(path -> {
                try {
                    snapshot.put(root.relativize(path).toString(), Files.readAllBytes(path));
                } catch (java.io.IOException e) {
                    throw new IllegalStateException("Could not snapshot object storage", e);
                }
            });
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Could not snapshot object storage", e);
        }
        return Map.copyOf(snapshot);
    }

    private Path resolve(String tenantId, String key) {
        Path tenantRoot = root.resolve(tenantId).normalize();
        Path relativeKey = Path.of(key);
        if (!tenantId.matches("[0-9a-fA-F-]{36}") || relativeKey.isAbsolute()
                || key.isBlank() || key.contains("\\") || relativeKey.startsWith("..")) {
            throw new IllegalArgumentException("Invalid object key");
        }
        Path target = tenantRoot.resolve(relativeKey).normalize();
        if (!target.startsWith(tenantRoot) || target.equals(tenantRoot)) {
            throw new IllegalArgumentException("Object key escapes tenant storage");
        }
        return target;
    }
}
