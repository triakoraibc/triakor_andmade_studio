package com.humancraft.platform;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "object-storage.provider", havingValue = "local", matchIfMissing = true)
public class LocalObjectStorage implements ObjectStorage {
    private final Path root;
    private final DownloadGrantSigner grantSigner;

    public LocalObjectStorage(
            DownloadGrantSigner grantSigner,
            @Value("${object-storage.root:./data/object-storage}") String root) {
        this.grantSigner = grantSigner;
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
    public String createDownloadAuthorization(String tenantId, String resourceId, long ttlSeconds) {
        return grantSigner.create(tenantId, resourceId, ttlSeconds);
    }

    @Override
    public boolean authorizeDownload(String tenantId, String resourceId, String authorization) {
        return grantSigner.authorize(tenantId, resourceId, authorization);
    }

    private Path resolve(String tenantId, String key) {
        Path tenantRoot = root.resolve(tenantId).normalize();
        Path relativeKey = Path.of(ObjectStorageKey.normalize(tenantId, key));
        Path target = tenantRoot.resolve(relativeKey).normalize();
        if (!target.startsWith(tenantRoot) || target.equals(tenantRoot)) {
            throw new IllegalArgumentException("Object key escapes tenant storage");
        }
        return target;
    }
}
