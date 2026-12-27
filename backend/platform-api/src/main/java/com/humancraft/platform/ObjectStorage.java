package com.humancraft.platform;

import java.util.Map;

public interface ObjectStorage {
    String put(String tenantId, String key, byte[] content, String mediaType);
    byte[] get(String tenantId, String key);
    boolean exists(String tenantId, String key);
    void remove(String tenantId, String key);
    String createDownloadAuthorization(String tenantId, String key, long ttlSeconds);
    boolean authorizeDownload(String tenantId, String key, String authorization);
    Map<String, byte[]> snapshot();
}
