package com.humancraft.platform;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URI;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

class S3ObjectStorageIntegrationTest {
    @Test
    void s3CompatibleServiceStoresTenantScopedObjectsAndValidatesGrants() {
        String endpoint = System.getenv("S3_COMPATIBLE_ENDPOINT");
        assumeTrue(endpoint != null && !endpoint.isBlank(),
            "Set S3_COMPATIBLE_ENDPOINT to run the S3-compatible integration test");
        String bucket = System.getenv().getOrDefault("S3_COMPATIBLE_BUCKET", "humancraft-test");
        String accessKey = System.getenv().getOrDefault("AWS_ACCESS_KEY_ID", "test");
        String secretKey = System.getenv().getOrDefault("AWS_SECRET_ACCESS_KEY", "test");
        String region = System.getenv().getOrDefault("AWS_REGION", "us-east-1");

        try (S3Client client = S3Client.builder()
                .region(Region.of(region))
                .endpointOverride(URI.create(endpoint))
                .credentialsProvider(StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(accessKey, secretKey)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            S3ObjectStorage storage = new S3ObjectStorage(
                client, bucket, new DownloadGrantSigner("test-object-storage-signing-secret-at-least-32"));
            String tenantId = UUID.randomUUID().toString();
            String otherTenantId = UUID.randomUUID().toString();
            String resourceId = UUID.randomUUID().toString();
            String key = "assets/" + UUID.randomUUID() + ".bin";
            byte[] content = new byte[]{4, 5, 6};
            try {
                storage.put(tenantId, key, content, "application/octet-stream");
                assertTrue(storage.exists(tenantId, key));
                assertArrayEquals(content, storage.get(tenantId, key));
                assertFalse(storage.exists(otherTenantId, key));
                assertNull(storage.get(otherTenantId, key));

                String grant = storage.createDownloadAuthorization(tenantId, resourceId, 60);
                assertTrue(storage.authorizeDownload(tenantId, resourceId, grant));
                assertFalse(storage.authorizeDownload(otherTenantId, resourceId, grant));
                assertFalse(storage.authorizeDownload(tenantId, UUID.randomUUID().toString(), grant));
                assertFalse(grant.contains(key));
            } finally {
                storage.remove(tenantId, key);
            }
            assertFalse(storage.exists(tenantId, key));
        }
    }
}
