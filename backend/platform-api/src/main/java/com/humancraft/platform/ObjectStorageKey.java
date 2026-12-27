package com.humancraft.platform;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.UUID;

final class ObjectStorageKey {
    private ObjectStorageKey() {}

    static String normalize(String tenantId, String key) {
        try {
            UUID.fromString(tenantId);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("Invalid tenant ID for object storage", e);
        }
        if (key == null || key.isBlank() || key.contains("\\") || key.contains(":")) {
            throw new IllegalArgumentException("Invalid object key");
        }
        try {
            Path relativeKey = Path.of(key);
            Path normalized = relativeKey.normalize();
            String result = normalized.toString().replace('\\', '/');
            if (relativeKey.isAbsolute() || relativeKey.startsWith("..")
                    || result.isBlank() || result.equals(".") || result.equals("..")
                    || result.startsWith("../")) {
                throw new IllegalArgumentException("Object key escapes tenant storage");
            }
            return result;
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Invalid object key", e);
        }
    }

    static String forTenant(String tenantId, String key) {
        return tenantId + "/" + normalize(tenantId, key);
    }
}
