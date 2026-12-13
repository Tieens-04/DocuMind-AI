package com.documind.infrastructure.security;

import com.documind.infrastructure.storage.StorageProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Fails closed at startup when the {@code prod} profile is active with insecure dev fallback,
 * missing or default credentials (Postgres, Redis, MinIO), missing/dev CORS allowlist origins,
 * or loopback {@code PUBLIC_BASE_URL}.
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
        validateDevCallerFallbackDisabled();
        validateDatasourcePassword();
        validateRedisPassword();
        validateMinioCredentials();
        validateCorsOrigins();
        validatePublicBaseUrl();
    }

    private void validateDevCallerFallbackDisabled() {
        String raw = environment.getProperty("documind.security.dev-caller-fallback.enabled", "false");
        if (Boolean.parseBoolean(raw.trim())) {
            throw new IllegalStateException(
                "documind.security.dev-caller-fallback.enabled must be false in prod profile"
            );
        }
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

    private void validateRedisPassword() {
        String configuredPassword = environment.getProperty("spring.data.redis.password");
        if (configuredPassword == null || configuredPassword.isBlank()) {
            throw new IllegalStateException(
                "REDIS_PASSWORD (spring.data.redis.password) must not be blank in prod profile"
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
        List<String> origins = readConfiguredCorsOrigins();
        if (origins.isEmpty()) {
            throw new IllegalStateException(
                "CORS_ALLOWED_ORIGINS (documind.security.cors.allowed-origins) must be explicitly set to non-dev origins in prod profile"
            );
        }
        for (String origin : origins) {
            validateProdHttpUrl("CORS_ALLOWED_ORIGINS", origin, true);
        }
    }

    private List<String> readConfiguredCorsOrigins() {
        List<String> origins = new ArrayList<>();
        String direct = environment.getProperty("documind.security.cors.allowed-origins");
        if (direct != null && !direct.isBlank()) {
            for (String token : direct.split(",")) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    origins.add(trimmed);
                }
            }
        }
        for (int i = 0; ; i++) {
            String indexed = environment.getProperty("documind.security.cors.allowed-origins[" + i + "]");
            if (indexed == null) {
                break;
            }
            String trimmed = indexed.trim();
            if (!trimmed.isEmpty()) {
                origins.add(trimmed);
            }
        }
        return origins;
    }

    private void validatePublicBaseUrl() {
        String configured = environment.getProperty("documind.storage.preview-public-base-url");
        if (configured == null) {
            configured = environment.getProperty("PUBLIC_BASE_URL");
        }
        if (configured == null || configured.isBlank()) {
            return;
        }
        validateProdHttpUrl("PUBLIC_BASE_URL", configured.trim(), false);
    }

    private void validateProdHttpUrl(String settingName, String rawUrl, boolean rejectWildcard) {
        if (rejectWildcard && rawUrl.contains("*")) {
            throw new IllegalStateException(
                settingName + " must not contain wildcard origins in prod profile: " + rawUrl
            );
        }
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                settingName + " contains an invalid URI in prod profile: " + rawUrl,
                ex
            );
        }
        String scheme = uri.getScheme();
        if (scheme == null
            || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalStateException(
                settingName + " must use http or https scheme in prod profile: " + rawUrl
            );
        }
        String host = uri.getHost();
        if (host == null || host.isBlank() || isLoopbackOrUnspecifiedHost(host)) {
            throw new IllegalStateException(
                settingName + " must not target loopback or unspecified hosts in prod profile: " + rawUrl
            );
        }
    }

    private boolean isLoopbackOrUnspecifiedHost(String rawHost) {
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isEmpty()
            || "localhost".equals(host)
            || host.endsWith(".localhost")
            || "0.0.0.0".equals(host)
            || "::".equals(host)
            || "::1".equals(host)
            || host.startsWith("127.")) {
            return true;
        }
        if (host.indexOf(':') >= 0) {
            try {
                InetAddress address = InetAddress.getByName(host);
                return address.isLoopbackAddress() || address.isAnyLocalAddress();
            } catch (UnknownHostException ex) {
                return true;
            }
        }
        return false;
    }
}
