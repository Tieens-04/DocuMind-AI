package com.documind.infrastructure.storage;

import com.documind.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.DeleteBucketPolicyRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutBucketPolicyRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class MinioAnonymousAccessIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private MinioBucketPolicyEnforcer minioBucketPolicyEnforcer;

    @Test
    void enforcerStripsPublicBucketPolicyAndBlocksDirectAnonymousHttpGet() throws IOException, InterruptedException {
        String bucket = storageProperties.bucket();
        String key = "it-dept/anonymous-probe.txt";
        try {
            s3Client.putObject(
                PutObjectRequest.builder().bucket(bucket).key(key).contentType("text/plain").build(),
                RequestBody.fromString("confidential-internal-payload", StandardCharsets.UTF_8)
            );

            String publicReadPolicy = """
                {
                  "Version": "2012-10-17",
                  "Statement": [
                    {
                      "Effect": "Allow",
                      "Principal": {"AWS": ["*"]},
                      "Action": ["s3:GetObject"],
                      "Resource": ["arn:aws:s3:::%s/*"]
                    }
                  ]
                }
                """.formatted(bucket);
            s3Client.putBucketPolicy(PutBucketPolicyRequest.builder().bucket(bucket).policy(publicReadPolicy).build());

            URI directObjectUri = URI.create(storageProperties.endpoint() + "/" + bucket + "/" + key);
            try (HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build()) {
                HttpRequest anonymousGet = HttpRequest.newBuilder(directObjectUri)
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();

                HttpResponse<String> beforeEnforcement = httpClient.send(anonymousGet, HttpResponse.BodyHandlers.ofString());
                assertThat(beforeEnforcement.statusCode()).isEqualTo(200);

                minioBucketPolicyEnforcer.enforcePrivateBucket();

                HttpResponse<String> afterEnforcement = httpClient.send(anonymousGet, HttpResponse.BodyHandlers.ofString());
                assertThat(afterEnforcement.statusCode()).isEqualTo(403);
            }
        } finally {
            try {
                s3Client.deleteBucketPolicy(DeleteBucketPolicyRequest.builder().bucket(bucket).build());
            } catch (S3Exception ignored) {
                // Policy may already be absent after enforcement or if setup failed early.
            }
            try {
                s3Client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
            } catch (S3Exception ignored) {
                // Probe object may not exist if putObject failed.
            }
        }
    }
}
