package com.documind.infrastructure.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteBucketPolicyRequest;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.time.Duration;

/**
 * Removes any public/anonymous S3 bucket policy on startup so documents remain accessible only
 * through authenticated backend APIs and short-lived presigned/signed flows.
 */
@Component
public class MinioBucketPolicyEnforcer implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(MinioBucketPolicyEnforcer.class);
    private static final Duration STARTUP_API_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration STARTUP_ATTEMPT_TIMEOUT = Duration.ofSeconds(1);

    private final S3Client s3Client;
    private final StorageProperties storageProperties;
    private final Environment environment;
    private final boolean enforcePrivateBucket;

    public MinioBucketPolicyEnforcer(
        S3Client s3Client,
        StorageProperties storageProperties,
        Environment environment,
        @Value("${documind.storage.enforce-private-bucket:true}") boolean enforcePrivateBucket
    ) {
        this.s3Client = s3Client;
        this.storageProperties = storageProperties;
        this.environment = environment;
        this.enforcePrivateBucket = enforcePrivateBucket;
    }

    @Override
    public void afterSingletonsInstantiated() {
        enforcePrivateBucket();
    }

    public void enforcePrivateBucket() {
        if (!enforcePrivateBucket) {
            return;
        }
        String bucket = storageProperties.bucket();
        AwsRequestOverrideConfiguration shortTimeout = AwsRequestOverrideConfiguration.builder()
            .apiCallTimeout(STARTUP_API_TIMEOUT)
            .apiCallAttemptTimeout(STARTUP_ATTEMPT_TIMEOUT)
            .build();
        try {
            s3Client.deleteBucketPolicy(DeleteBucketPolicyRequest.builder()
                .bucket(bucket)
                .overrideConfiguration(shortTimeout)
                .build());
            log.info("Verified private bucket policy (cleared any custom bucket policy) for bucket={}", bucket);
        } catch (NoSuchBucketException ex) {
            log.debug("MinIO bucket {} does not exist yet during private policy enforcement", bucket);
        } catch (S3Exception ex) {
            if (ex.statusCode() == 404) {
                log.debug("MinIO bucket {} already has no bucket policy (404)", bucket);
                return;
            }
            handleEnforcementFailure(bucket, ex);
        } catch (SdkException ex) {
            handleEnforcementFailure(bucket, ex);
        }
    }

    private void handleEnforcementFailure(String bucket, SdkException ex) {
        if (environment.acceptsProfiles(Profiles.of("prod"))) {
            throw new IllegalStateException(
                "Failed to enforce private MinIO bucket policy for '" + bucket + "' in prod profile",
                ex
            );
        }
        log.warn(
            "Unable to verify/delete MinIO bucket policy for bucket={} during non-prod startup: {}",
            bucket,
            ex.getMessage()
        );
    }
}
