package com.documind.infrastructure.security;

import com.documind.infrastructure.storage.StorageProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProdSecurityStartupValidatorTest {

    private static final String STRONG_DB_PASSWORD = "prod-strong-db-password-2026";
    private static final String STRONG_MINIO_USER = "prod_minio_service_user";
    private static final String STRONG_MINIO_SECRET = "prod-strong-minio-secret-2026";

    @Test
    void skipsValidationWhenProdProfileIsInactive() {
        MockEnvironment env = new MockEnvironment()
            .withProperty("spring.datasource.password", ProdSecurityStartupValidator.DEFAULT_DEV_DB_PASSWORD);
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

    private static MockEnvironment prodEnv(String dbPassword, String corsOrigins) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod");
        if (dbPassword != null) {
            env.setProperty("spring.datasource.password", dbPassword);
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
