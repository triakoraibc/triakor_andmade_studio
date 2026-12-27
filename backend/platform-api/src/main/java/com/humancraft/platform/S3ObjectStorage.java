package com.humancraft.platform;

import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

public final class S3ObjectStorage implements ObjectStorage {
    private final S3Client client;
    private final String bucket;
    private final DownloadGrantSigner grantSigner;

    public S3ObjectStorage(S3Client client, String bucket, DownloadGrantSigner grantSigner) {
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalStateException("OBJECT_STORAGE_S3_BUCKET must be configured for S3 storage");
        }
        this.client = client;
        this.bucket = bucket;
        this.grantSigner = grantSigner;
    }

    @Override
    public String put(String tenantId, String key, byte[] content, String mediaType) {
        client.putObject(
            PutObjectRequest.builder()
                .bucket(bucket)
                .key(ObjectStorageKey.forTenant(tenantId, key))
                .contentType(mediaType)
                .contentLength((long) content.length)
                .serverSideEncryption(ServerSideEncryption.AES256)
                .build(),
            RequestBody.fromBytes(content));
        return key;
    }

    @Override
    public byte[] get(String tenantId, String key) {
        try {
            ResponseBytes<?> response = client.getObjectAsBytes(GetObjectRequest.builder()
                .bucket(bucket)
                .key(ObjectStorageKey.forTenant(tenantId, key))
                .build());
            return response.asByteArray();
        } catch (S3Exception e) {
            if (isMissingObject(e)) return null;
            throw e;
        }
    }

    @Override
    public boolean exists(String tenantId, String key) {
        try {
            client.headObject(HeadObjectRequest.builder()
                .bucket(bucket)
                .key(ObjectStorageKey.forTenant(tenantId, key))
                .build());
            return true;
        } catch (S3Exception e) {
            if (isMissingObject(e)) return false;
            throw e;
        }
    }

    private boolean isMissingObject(S3Exception exception) {
        if (exception.statusCode() != 404) return false;
        if (exception instanceof NoSuchKeyException) return true;
        if (exception.awsErrorDetails() == null) return false;
        String errorCode = exception.awsErrorDetails().errorCode();
        return "NoSuchKey".equals(errorCode) || "NotFound".equals(errorCode);
    }

    @Override
    public void remove(String tenantId, String key) {
        client.deleteObject(DeleteObjectRequest.builder()
            .bucket(bucket)
            .key(ObjectStorageKey.forTenant(tenantId, key))
            .build());
    }

    @Override
    public String createDownloadAuthorization(String tenantId, String resourceId, long ttlSeconds) {
        return grantSigner.create(tenantId, resourceId, ttlSeconds);
    }

    @Override
    public boolean authorizeDownload(String tenantId, String resourceId, String authorization) {
        return grantSigner.authorize(tenantId, resourceId, authorization);
    }
}
