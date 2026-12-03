package com.documind.infrastructure.security;

import com.documind.infrastructure.storage.StorageProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Fails closed at startup when the {@code prod} profile is active without explicit non-dev
 * database credentials, MinIO credentials, and CORS allowlist origins.
 */
@Component
public class ProdSecurityStartupValidator implements SmartInitializingSingleton {

    static final String DEFAULT_DEV_DB_PASSWORD = "documind_secret";
    static final String DEFAULT_DEV_MINIO_USER = "documind_minio";
    static final String DEFAULT_DEV_MINIO_PASSWORD = "documind_minio_secret";

    private final Environment environment;
    private final StorageProperties storageProperties;
    private final ObjectProvider<JdbcConnectionDetails> jdbcConnectionDetailsProvider;

    public ProdSecurityStartupValidator(
        Environment environment,
        StorageProperties storageProperties,
        ObjectProvider<JdbcConnectionDetails> jdbcConnectionDetailsProvider
    ) {
        this.environment = environment;
        this.storageProperties = storageProperties;
        this.jdbcConnectionDetailsProvider = jdbcConnectionDetailsProvider;
    }

    @Override
    public void afterSingletonsInstantiated() {
        validate();
    }

    public void validate() {
        if (!environment.acceptsProfiles(Profiles.of("prod"))) {
            return;
        }
        validateDatasourcePassword();
        validateMinioCredentials();
        validateCorsOrigins();
    }

    private void validateDatasourcePassword() {
        String configuredPassword = environment.getProperty("spring.datasource.password");
        if (configuredPassword != null && !configuredPassword.isBlank()) {
            if (DEFAULT_DEV_DB_PASSWORD.equals(configuredPassword.trim())) {
                throw new IllegalStateException(
                    "POSTGRES_PASSWORD must be overridden from the dev default in prod profile"
                );
            }
            return;
        }

        // Allow @ServiceConnection (Testcontainers) to supply a generated password when POSTGRES_PASSWORD is unset.
        JdbcConnectionDetails connectionDetails = jdbcConnectionDetailsProvider.getIfAvailable();
        String detailsPassword = connectionDetails != null ? connectionDetails.getPassword() : null;
        if (detailsPassword == null || detailsPassword.isBlank()) {
            throw new IllegalStateException("POSTGRES_PASSWORD must not be blank in prod profile");
        }
        if (DEFAULT_DEV_DB_PASSWORD.equals(detailsPassword.trim())) {
            throw new IllegalStateException(
                "POSTGRES_PASSWORD must be overridden from the dev default in prod profile"
            );
        }
    }

    private void validateMinioCredentials() {
        String accessKey = storageProperties.accessKey() != null ? storageProperties.accessKey().trim() : "";
        String secretKey = storageProperties.secretKey() != null ? storageProperties.secretKey().trim() : "";

        if (accessKey.isEmpty() || DEFAULT_DEV_MINIO_USER.equals(accessKey)) {
            throw new IllegalStateException(
                "MINIO_ROOT_USER must be set and must not use the dev default in prod profile"
            );
        }
        if (secretKey.isEmpty() || DEFAULT_DEV_MINIO_PASSWORD.equals(secretKey)) {
            throw new IllegalStateException(
                "MINIO_ROOT_PASSWORD must be set and must not use the dev default in prod profile"
            );
        }
    }

    private void validateCorsOrigins() {
        if (!hasExplicitCorsOrigins()) {
            throw new IllegalStateException(
                "CORS_ALLOWED_ORIGINS (documind.security.cors.allowed-origins) must be explicitly set in prod profile"
            );
        }
    }

    private boolean hasExplicitCorsOrigins() {
        String direct = environment.getProperty("documind.security.cors.allowed-origins");
        if (direct != null && !direct.isBlank()) {
            return true;
        }
        String indexedFirst = environment.getProperty("documind.security.cors.allowed-origins[0]");
        return indexedFirst != null && !indexedFirst.isBlank();
    }
}
