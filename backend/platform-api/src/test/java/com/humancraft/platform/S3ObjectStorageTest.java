package com.humancraft.platform;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

class S3ObjectStorageTest {
    private static final String TENANT_ID = UUID.randomUUID().toString();
    private static final String SIGNING_SECRET = "test-object-storage-signing-secret-at-least-32";

    @Test
    void missingObjectsAreReportedWithoutMaskingOtherNotFoundErrors() {
        S3Client client = mock(S3Client.class);
        S3Exception missingObject = NoSuchKeyException.builder().statusCode(404).build();
        when(client.getObjectAsBytes(any(GetObjectRequest.class))).thenThrow(missingObject);
        when(client.headObject(any(HeadObjectRequest.class))).thenThrow(missingObject);
        S3ObjectStorage storage = storage(client);

        assertNull(storage.get(TENANT_ID, "assets/missing"));
        assertFalse(storage.exists(TENANT_ID, "assets/missing"));
    }

    @Test
    void missingBucketErrorsAreNotTreatedAsMissingObjects() {
        S3Client client = mock(S3Client.class);
        S3Exception missingBucket = NoSuchBucketException.builder().statusCode(404).build();
        when(client.getObjectAsBytes(any(GetObjectRequest.class))).thenThrow(missingBucket);
        when(client.headObject(any(HeadObjectRequest.class))).thenThrow(missingBucket);
        S3ObjectStorage storage = storage(client);

        assertThrows(S3Exception.class, () -> storage.get(TENANT_ID, "assets/object"));
        assertThrows(S3Exception.class, () -> storage.exists(TENANT_ID, "assets/object"));
    }

    private S3ObjectStorage storage(S3Client client) {
        return new S3ObjectStorage(
            client, "humancraft-test", new DownloadGrantSigner(SIGNING_SECRET));
    }

}
