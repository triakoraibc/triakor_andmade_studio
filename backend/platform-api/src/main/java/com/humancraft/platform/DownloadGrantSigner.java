package com.humancraft.platform;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class DownloadGrantSigner {
    static final long MAX_TTL_SECONDS = 300;

    private final byte[] signingKey;

    public DownloadGrantSigner(@Value("${object-storage.signing-secret}") String signingSecret) {
        this.signingKey = signingSecret.getBytes(StandardCharsets.UTF_8);
        if (signingKey.length < 32) {
            throw new IllegalStateException("OBJECT_STORAGE_SIGNING_SECRET must contain at least 32 UTF-8 bytes");
        }
    }

    public String create(String tenantId, String resourceId, long ttlSeconds) {
        validateResource(tenantId, resourceId);
        if (ttlSeconds <= 0 || ttlSeconds > MAX_TTL_SECONDS) {
            throw new IllegalArgumentException("Download authorization TTL must be between 1 and 300 seconds");
        }
        long expiresAt = System.currentTimeMillis() + ttlSeconds * 1000;
        String payload = tenantId + ":" + resourceId + ":" + expiresAt;
        return payload + ":" + sign(payload);
    }

    public boolean authorize(String tenantId, String resourceId, String authorization) {
        if (authorization == null) return false;
        int lastColon = authorization.lastIndexOf(':');
        if (lastColon < 0) return false;
        String payload = authorization.substring(0, lastColon);
        String suppliedSignature = authorization.substring(lastColon + 1);
        if (!MessageDigest.isEqual(sign(payload).getBytes(StandardCharsets.US_ASCII),
                suppliedSignature.getBytes(StandardCharsets.US_ASCII))) return false;
        String[] parts = payload.split(":", 4);
        if (parts.length != 3 || !parts[0].equals(tenantId) || !parts[1].equals(resourceId)) return false;
        try {
            return Long.parseLong(parts[2]) > System.currentTimeMillis();
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("Could not sign download authorization", e);
        }
    }

    private void validateResource(String tenantId, String resourceId) {
        try {
            java.util.UUID.fromString(tenantId);
            java.util.UUID.fromString(resourceId);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("Download authorization requires UUID tenant and resource IDs", e);
        }
    }
}
