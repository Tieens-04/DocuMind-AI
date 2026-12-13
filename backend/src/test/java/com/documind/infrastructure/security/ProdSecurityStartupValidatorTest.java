package com.documind.infrastructure.security;

import com.documind.infrastructure.storage.StorageProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProdSecurityStartupValidatorTest {

    private static final String STRONG_DB_PASSWORD = "prod-strong-db-password-2026";
    private static final String STRONG_REDIS_PASSWORD = "prod-strong-redis-password-2026";
    private static final String STRONG_MINIO_USER = "prod_minio_service_user";
    private static final String STRONG_MINIO_SECRET = "prod-strong-minio-secret-2026";

    @Test
    void skipsValidationWhenProdProfileIsInactive() {
        MockEnvironment env = new MockEnvironment()
            .withProperty("spring.datasource.password", ProdSecurityStartupValidator.DEFAULT_DEV_DB_PASSWORD)
            .withProperty("spring.data.redis.password", "");
        env.setActiveProfiles("dev");
        StorageProperties devStorage = new StorageProperties(
            "http://localhost:9000",
            ProdSecurityStartupValidator.DEFAULT_DEV_MINIO_USER,
            ProdSecurityStartupValidator.DEFAULT_DEV_MINIO_PASSWORD,
            "documind-documents",
            "us-east-1"
        );
        ProdSecurityStartupValidator validator = new ProdSecurityStartupValidator(env, devStorage, emptyJdbcProvider());

        assertThatCode(validator::afterSingletonsInstantiated).doesNotThrowAnyException();
    }

    @Test
    void passesInProdWhenStrongSecretsAndExplicitCorsAreConfigured() {
        MockEnvironment env = prodEnv(STRONG_DB_PASSWORD, "https://app.documind.ai");
        ProdSecurityStartupValidator validator =
            new ProdSecurityStartupValidator(env, strongStorage(), emptyJdbcProvider());

        assertThatCode(validator::validate).doesNotThrowAnyException();
    }

    @Test
    void passesInProdWithIndexedCorsPropertyAndServiceConnectionPassword() {
        MockEnvironment env = new MockEnvironment()
            .withProperty("spring.data.redis.password", STRONG_REDIS_PASSWORD)
            .withProperty("documind.security.cors.allowed-origins[0]", "https://app.documind.ai");
        env.setActiveProfiles("prod");
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("jdbcConnectionDetails", new JdbcConnectionDetails() {
            @Override
            public String getUsername() {
                return "documind";
            }

            @Override
            public String getPassword() {
                return STRONG_DB_PASSWORD;
            }

            @Override
            public String getJdbcUrl() {
                return "jdbc:postgresql://localhost:5432/documind";
            }
        });
        ProdSecurityStartupValidator validator = new ProdSecurityStartupValidator(
            env,
            strongStorage(),
            beanFactory.getBeanProvider(JdbcConnectionDetails.class)
        );

        assertThatCode(validator::validate).doesNotThrowAnyException();
    }

    @Test
    void failsClosedInProdWhenDatabasePasswordIsMissingOrDevDefault() {
        ProdSecurityStartupValidator blankDbValidator = new ProdSecurityStartupValidator(
            prodEnv(" ", "https://app.documind.ai"),
            strongStorage(),
            emptyJdbcProvider()
        );
        assertThatThrownBy(blankDbValidator::validate)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("POSTGRES_PASSWORD");

        ProdSecurityStartupValidator defaultDbValidator = new ProdSecurityStartupValidator(
            prodEnv(ProdSecurityStartupValidator.DEFAULT_DEV_DB_PASSWORD, "https://app.documind.ai"),
            strongStorage(),
            emptyJdbcProvider()
        );
        assertThatThrownBy(defaultDbValidator::validate)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("POSTGRES_PASSWORD");
    }

    @Test
    void failsClosedInProdWhenRedisPasswordIsMissingOrBlank() {
        for (String missingOrBlank : new String[] {null, "", "   "}) {
            ProdSecurityStartupValidator validator = new ProdSecurityStartupValidator(
                prodEnv(STRONG_DB_PASSWORD, missingOrBlank, "https://app.documind.ai"),
                strongStorage(),
                emptyJdbcProvider()
            );

            assertThatThrownBy(validator::validate)
                .as("Redis password '%s' must fail closed in prod", missingOrBlank)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("REDIS_PASSWORD");
        }
    }

    @Test
    void failsClosedInProdWhenMinioCredentialsAreBlankOrDevDefaults() {
        MockEnvironment env = prodEnv(STRONG_DB_PASSWORD, "https://app.documind.ai");

        ProdSecurityStartupValidator defaultUserValidator = new ProdSecurityStartupValidator(
            env,
            new StorageProperties(
                "http://minio:9000",
                ProdSecurityStartupValidator.DEFAULT_DEV_MINIO_USER,
                STRONG_MINIO_SECRET,
                "documind-documents",
                "us-east-1"
            ),
            emptyJdbcProvider()
        );
        assertThatThrownBy(defaultUserValidator::validate)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("MINIO_ROOT_USER");

        ProdSecurityStartupValidator defaultSecretValidator = new ProdSecurityStartupValidator(
            env,
            new StorageProperties(
                "http://minio:9000",
                STRONG_MINIO_USER,
                ProdSecurityStartupValidator.DEFAULT_DEV_MINIO_PASSWORD,
                "documind-documents",
                "us-east-1"
            ),
            emptyJdbcProvider()
        );
        assertThatThrownBy(defaultSecretValidator::validate)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("MINIO_ROOT_PASSWORD");
    }

    @Test
    void failsClosedInProdWhenCorsOriginsAreMissingOrBlank() {
        ProdSecurityStartupValidator validator = new ProdSecurityStartupValidator(
            prodEnv(STRONG_DB_PASSWORD, "  "),
            strongStorage(),
            emptyJdbcProvider()
        );

        assertThatThrownBy(validator::validate)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("CORS_ALLOWED_ORIGINS");
    }

    @Test
    void failsClosedInProdWhenDevCallerFallbackIsEnabled() {
        MockEnvironment env = prodEnv(STRONG_DB_PASSWORD, "https://app.documind.ai")
            .withProperty("documind.security.dev-caller-fallback.enabled", "true");
        ProdSecurityStartupValidator validator =
            new ProdSecurityStartupValidator(env, strongStorage(), emptyJdbcProvider());

        assertThatThrownBy(validator::validate)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("dev-caller-fallback");
    }

    @Test
    void failsClosedInProdWhenCorsOriginsAreInvalidWildcardOrLoopback() {
        List<String> invalidCorsConfigs = List.of(
            " , ",
            "https://*.documind.ai",
            "https://app documind.ai",
            "ftp://app.documind.ai",
            "app.documind.ai",
            "https://",
            "http://localhost:3002",
            "http://sub.localhost:3002",
            "http://localhost.:3002",
            "http://127.0.0.1:3002",
            "http://[::1]:3002",
            "http://[0:0:0:0:0:0:0:1]:3002",
            "http://[0:0:0:0:0:0:0:0]:3002",
            "http://0.0.0.0:3002",
            "http://[::]:3002",
            "https://app.documind.ai,http://localhost:3002"
        );

        for (String corsOrigins : invalidCorsConfigs) {
            ProdSecurityStartupValidator validator = new ProdSecurityStartupValidator(
                prodEnv(STRONG_DB_PASSWORD, corsOrigins),
                strongStorage(),
                emptyJdbcProvider()
            );

            assertThatThrownBy(validator::validate)
                .as("CORS origins '%s' must fail closed in prod", corsOrigins)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CORS_ALLOWED_ORIGINS");
        }

        MockEnvironment indexedMixedEnv = new MockEnvironment()
            .withProperty("spring.datasource.password", STRONG_DB_PASSWORD)
            .withProperty("spring.data.redis.password", STRONG_REDIS_PASSWORD)
            .withProperty("documind.security.cors.allowed-origins[0]", "https://app.documind.ai")
            .withProperty("documind.security.cors.allowed-origins[1]", "http://127.0.0.1:3002");
        indexedMixedEnv.setActiveProfiles("prod");

        ProdSecurityStartupValidator indexedValidator =
            new ProdSecurityStartupValidator(indexedMixedEnv, strongStorage(), emptyJdbcProvider());
        assertThatThrownBy(indexedValidator::validate)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("CORS_ALLOWED_ORIGINS");
    }

    @Test
    void passesInProdForNonLoopbackInternalHttpAndMultiOriginCors() {
        for (String corsOrigins : List.of(
            "http://documind.internal",
            "https://app.documind.ai, http://documind.internal:3002",
            "http://[2001:db8::1]:3002"
        )) {
            ProdSecurityStartupValidator validator = new ProdSecurityStartupValidator(
                prodEnv(STRONG_DB_PASSWORD, corsOrigins),
                strongStorage(),
                emptyJdbcProvider()
            );

            assertThatCode(validator::validate)
                .as("Valid prod CORS origins '%s' should pass", corsOrigins)
                .doesNotThrowAnyException();
        }
    }

    @Test
    void validatesOptionalPublicBaseUrlInProd() {
        for (String blankOrNull : new String[] {null, "", "   "}) {
            MockEnvironment env = prodEnv(STRONG_DB_PASSWORD, "https://app.documind.ai");
            if (blankOrNull != null) {
                env.setProperty("PUBLIC_BASE_URL", blankOrNull);
            }
            ProdSecurityStartupValidator validator =
                new ProdSecurityStartupValidator(env, strongStorage(), emptyJdbcProvider());
            assertThatCode(validator::validate).doesNotThrowAnyException();
        }

        MockEnvironment validHttpsPublicUrl = prodEnv(STRONG_DB_PASSWORD, "https://app.documind.ai")
            .withProperty("PUBLIC_BASE_URL", "https://api.documind.ai");
        assertThatCode(
            new ProdSecurityStartupValidator(validHttpsPublicUrl, strongStorage(), emptyJdbcProvider())::validate
        ).doesNotThrowAnyException();

        MockEnvironment validInternalHttpPublicUrl = prodEnv(STRONG_DB_PASSWORD, "https://app.documind.ai")
            .withProperty("documind.storage.preview-public-base-url", "http://api.documind.internal");
        assertThatCode(
            new ProdSecurityStartupValidator(validInternalHttpPublicUrl, strongStorage(), emptyJdbcProvider())::validate
        ).doesNotThrowAnyException();

        for (String invalidPublicUrl : List.of(
            "http://localhost:8081",
            "http://127.0.0.1:8081",
            "http://[::1]:8081",
            "http://0.0.0.0:8081",
            "ftp://api.documind.ai",
            "https://bad host"
        )) {
            MockEnvironment envWithPublicVar = prodEnv(STRONG_DB_PASSWORD, "https://app.documind.ai")
                .withProperty("PUBLIC_BASE_URL", invalidPublicUrl);
            assertThatThrownBy(
                new ProdSecurityStartupValidator(envWithPublicVar, strongStorage(), emptyJdbcProvider())::validate
            )
                .as("PUBLIC_BASE_URL '%s' must fail closed in prod", invalidPublicUrl)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PUBLIC_BASE_URL");

            MockEnvironment envWithProperty = prodEnv(STRONG_DB_PASSWORD, "https://app.documind.ai")
                .withProperty("documind.storage.preview-public-base-url", invalidPublicUrl);
            assertThatThrownBy(
                new ProdSecurityStartupValidator(envWithProperty, strongStorage(), emptyJdbcProvider())::validate
            )
                .as("preview-public-base-url '%s' must fail closed in prod", invalidPublicUrl)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PUBLIC_BASE_URL");
        }
    }

    private static MockEnvironment prodEnv(String dbPassword, String corsOrigins) {
        return prodEnv(dbPassword, STRONG_REDIS_PASSWORD, corsOrigins);
    }

    private static MockEnvironment prodEnv(String dbPassword, String redisPassword, String corsOrigins) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod");
        if (dbPassword != null) {
            env.setProperty("spring.datasource.password", dbPassword);
        }
        if (redisPassword != null) {
            env.setProperty("spring.data.redis.password", redisPassword);
        }
        if (corsOrigins != null) {
            env.setProperty("documind.security.cors.allowed-origins", corsOrigins);
        }
        return env;
    }

    private static StorageProperties strongStorage() {
        return new StorageProperties(
            "http://minio:9000",
            STRONG_MINIO_USER,
            STRONG_MINIO_SECRET,
            "documind-documents",
            "us-east-1"
        );
    }

    private static ObjectProvider<JdbcConnectionDetails> emptyJdbcProvider() {
        return new StaticListableBeanFactory().getBeanProvider(JdbcConnectionDetails.class);
    }
}
