package com.documind.infrastructure.storage;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteBucketPolicyRequest;
import software.amazon.awssdk.services.s3.model.DeleteBucketPolicyResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MinioBucketPolicyEnforcerTest {

    private static final StorageProperties STORAGE_PROPS = new StorageProperties(
        "http://localhost:9000",
        "minio-user",
        "minio-secret",
        "documind-documents",
        "us-east-1"
    );

    @Test
    void skipsDeleteBucketPolicyWhenEnforcementDisabled() {
        S3Client s3Client = mock(S3Client.class);
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("dev");
        MinioBucketPolicyEnforcer enforcer = new MinioBucketPolicyEnforcer(s3Client, STORAGE_PROPS, env, false);

        enforcer.afterSingletonsInstantiated();

        verify(s3Client, never()).deleteBucketPolicy(any(DeleteBucketPolicyRequest.class));
    }

    @Test
    void deletesBucketPolicyAndIgnoresNotFoundResponses() {
        S3Client s3Client = mock(S3Client.class);
        when(s3Client.deleteBucketPolicy(any(DeleteBucketPolicyRequest.class)))
            .thenReturn(DeleteBucketPolicyResponse.builder().build())
            .thenThrow(NoSuchBucketException.builder().message("No bucket").build())
            .thenThrow(S3Exception.builder().statusCode(404).message("NoSuchBucketPolicy").build());
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod");
        MinioBucketPolicyEnforcer enforcer = new MinioBucketPolicyEnforcer(s3Client, STORAGE_PROPS, env, true);

        assertThatCode(enforcer::enforcePrivateBucket).doesNotThrowAnyException();
        assertThatCode(enforcer::enforcePrivateBucket).doesNotThrowAnyException();
        assertThatCode(enforcer::enforcePrivateBucket).doesNotThrowAnyException();
    }

    @Test
    void warnsInNonProdAndFailsClosedInProdWhenMinioIsUnreachable() {
        S3Client s3Client = mock(S3Client.class);
        when(s3Client.deleteBucketPolicy(any(DeleteBucketPolicyRequest.class)))
            .thenThrow(SdkClientException.create("Connection refused"))
            .thenThrow(S3Exception.builder().statusCode(500).message("Internal Error").build());

        MockEnvironment devEnv = new MockEnvironment();
        devEnv.setActiveProfiles("dev");
        MinioBucketPolicyEnforcer devEnforcer = new MinioBucketPolicyEnforcer(s3Client, STORAGE_PROPS, devEnv, true);
        assertThatCode(devEnforcer::enforcePrivateBucket).doesNotThrowAnyException();

        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        MinioBucketPolicyEnforcer prodEnforcer = new MinioBucketPolicyEnforcer(s3Client, STORAGE_PROPS, prodEnv, true);
        assertThatThrownBy(prodEnforcer::enforcePrivateBucket)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("documind-documents");
    }
}
