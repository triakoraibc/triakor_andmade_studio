package com.humancraft.platform;

public interface ObjectStorage {
    String put(String tenantId, String key, byte[] content, String mediaType);
    byte[] get(String tenantId, String key);
    boolean exists(String tenantId, String key);
    void remove(String tenantId, String key);
    String createDownloadAuthorization(String tenantId, String resourceId, long ttlSeconds);
    boolean authorizeDownload(String tenantId, String resourceId, String authorization);
}
