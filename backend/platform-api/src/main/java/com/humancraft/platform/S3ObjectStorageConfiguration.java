package com.humancraft.platform;

import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "object-storage.provider", havingValue = "s3")
public class S3ObjectStorageConfiguration {
    @Bean(destroyMethod = "close")
    S3Client s3Client(
            @Value("${object-storage.s3.region:us-east-1}") String region,
            @Value("${object-storage.s3.endpoint:}") String endpoint,
            @Value("${object-storage.s3.path-style:false}") boolean pathStyle,
            @Value("${object-storage.s3.access-key:}") String accessKey,
            @Value("${object-storage.s3.secret-key:}") String secretKey) {
        var builder = S3Client.builder()
            .region(Region.of(region))
            .serviceConfiguration(S3Configuration.builder()
                .pathStyleAccessEnabled(pathStyle)
                .build());
        if (!endpoint.isBlank()) builder.endpointOverride(URI.create(endpoint));

        if (accessKey.isBlank() && secretKey.isBlank()) {
            builder.credentialsProvider(DefaultCredentialsProvider.create());
        } else if (accessKey.isBlank() || secretKey.isBlank()) {
            throw new IllegalStateException(
                "Both OBJECT_STORAGE_S3_ACCESS_KEY and OBJECT_STORAGE_S3_SECRET_KEY must be configured together");
        } else {
            builder.credentialsProvider(StaticCredentialsProvider.create(
                AwsBasicCredentials.create(accessKey, secretKey)));
        }
        return builder.build();
    }

    @Bean
    ObjectStorage s3ObjectStorage(
            S3Client client,
            DownloadGrantSigner grantSigner,
            @Value("${object-storage.s3.bucket:}") String bucket) {
        return new S3ObjectStorage(client, bucket, grantSigner);
    }
}
