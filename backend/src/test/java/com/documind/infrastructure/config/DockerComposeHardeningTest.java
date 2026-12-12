package com.documind.infrastructure.config;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class DockerComposeHardeningTest {

    private static final Pattern DIGEST_PINNED_CHAINGUARD =
        Pattern.compile("^\\s*image:\\s*cgr\\.dev/chainguard/[\\w-]+(?::[\\w.-]+)?@sha256:[0-9a-f]{64}\\s*$");
    private static final Pattern NEXT_TOP_LEVEL_OR_SERVICE =
        Pattern.compile("\\r?\\n(?:volumes:|  [a-z0-9-]+:)");

    @Test
    void chainguardImagesArePinnedBySha256Digest() throws IOException {
        List<String> chainguardLines = Files.readAllLines(resolveRepoPath("docker-compose.yml"), StandardCharsets.UTF_8)
            .stream()
            .filter(line -> line.contains("cgr.dev/chainguard/"))
            .toList();

        assertThat(chainguardLines).hasSize(2);
        assertThat(chainguardLines).allSatisfy(line ->
            assertThat(line).matches(DIGEST_PINNED_CHAINGUARD)
        );
    }

    @Test
    void minioInitPassesCredentialsViaEnvironmentNotInlineShellExpansion() throws IOException {
        String compose = Files.readString(resolveRepoPath("docker-compose.yml"), StandardCharsets.UTF_8);
        String minioInitSection = extractServiceSection(compose, "minio-init");

        assertThat(minioInitSection)
            .contains("MINIO_ROOT_USER: ${MINIO_ROOT_USER:-documind_minio}")
            .contains("MINIO_ROOT_PASSWORD: ${MINIO_ROOT_PASSWORD:-documind_minio_secret}")
            .contains("MINIO_BUCKET: ${MINIO_BUCKET:-documind-documents}")
            .contains("\"$$MINIO_ROOT_USER\"")
            .contains("\"$$MINIO_ROOT_PASSWORD\"")
            .contains("\"local/$$MINIO_BUCKET\"");

        int entrypointIndex = minioInitSection.indexOf("entrypoint:");
        assertThat(entrypointIndex).isGreaterThan(0);
        String entrypointScript = minioInitSection.substring(entrypointIndex);
        assertThat(entrypointScript)
            .doesNotContain("${MINIO_ROOT_USER")
            .doesNotContain("${MINIO_ROOT_PASSWORD")
            .doesNotContain("${MINIO_BUCKET");
    }

    @Test
    void redisPassesPasswordViaEnvironmentWithConditionalRequirepassAndAuthHealthcheck() throws IOException {
        String compose = Files.readString(resolveRepoPath("docker-compose.yml"), StandardCharsets.UTF_8);
        String redisSection = extractServiceSection(compose, "redis");

        assertThat(redisSection).contains("REDIS_PASSWORD: ${REDIS_PASSWORD:-}");

        int entrypointIndex = redisSection.indexOf("entrypoint:");
        int healthcheckIndex = redisSection.indexOf("healthcheck:");
        assertThat(entrypointIndex).isGreaterThan(0);
        assertThat(healthcheckIndex).isGreaterThan(entrypointIndex);

        String entrypointSection = redisSection.substring(entrypointIndex, healthcheckIndex);
        String healthcheckSection = redisSection.substring(healthcheckIndex);

        assertThat(entrypointSection)
            .contains("exec docker-entrypoint.sh redis-server")
            .contains("--appendonly yes")
            .contains("--maxmemory 192mb")
            .contains("--maxmemory-policy noeviction")
            .contains("[ -n \"$$REDIS_PASSWORD\" ]")
            .contains("--requirepass \"$$REDIS_PASSWORD\"")
            .doesNotContain("${REDIS_PASSWORD");

        assertThat(healthcheckSection)
            .contains("CMD-SHELL")
            .contains("REDISCLI_AUTH=\"$$REDIS_PASSWORD\" redis-cli ping")
            .contains("redis-cli ping")
            .contains("grep -q PONG")
            .doesNotContain("${REDIS_PASSWORD");
    }

    @Test
    void backendComposeAndDockerfileForwardAndUnsetOptionalPerfAndPublicBaseUrlVars() throws IOException {
        String compose = Files.readString(resolveRepoPath("docker-compose.yml"), StandardCharsets.UTF_8);
        String backendSection = extractServiceSection(compose, "backend");

        assertThat(backendSection)
            .contains("HIKARI_MAX_POOL_SIZE: ${HIKARI_MAX_POOL_SIZE:-}")
            .contains("HIKARI_MIN_IDLE: ${HIKARI_MIN_IDLE:-}")
            .contains("HIKARI_CONNECTION_TIMEOUT_MS: ${HIKARI_CONNECTION_TIMEOUT_MS:-}")
            .contains("REDIS_TIMEOUT: ${REDIS_TIMEOUT:-}")
            .contains("RAG_SSE_TIMEOUT: ${RAG_SSE_TIMEOUT:-}")
            .contains("RATE_LIMIT_REFRESH_PERIOD: ${RATE_LIMIT_REFRESH_PERIOD:-1m}")
            .contains("RATE_LIMIT_REFRESH_IP_LIMIT: ${RATE_LIMIT_REFRESH_IP_LIMIT:-60}")
            .contains("INGESTION_MAX_CONCURRENT_DOCS: ${INGESTION_MAX_CONCURRENT_DOCS:-}")
            .contains("INGESTION_MAX_CONCURRENT_BATCHES: ${INGESTION_MAX_CONCURRENT_BATCHES:-}")
            .contains("PUBLIC_BASE_URL: ${PUBLIC_BASE_URL:-}")
            .doesNotContain("REDIS_TIMEOUT: ${REDIS_TIMEOUT:-500ms}")
            .doesNotContain("RAG_SSE_TIMEOUT: ${RAG_SSE_TIMEOUT:-120s}")
            .doesNotContain("PUBLIC_BASE_URL: ${PUBLIC_BASE_URL:-http://");

        String backendDockerfile = Files.readString(resolveRepoPath("backend/Dockerfile"), StandardCharsets.UTF_8);
        for (String optionalVar : List.of(
            "JWT_SECRET",
            "HIKARI_MAX_POOL_SIZE",
            "HIKARI_MIN_IDLE",
            "HIKARI_CONNECTION_TIMEOUT_MS",
            "REDIS_TIMEOUT",
            "RAG_SSE_TIMEOUT",
            "INGESTION_MAX_CONCURRENT_DOCS",
            "INGESTION_MAX_CONCURRENT_BATCHES"
        )) {
            assertThat(backendDockerfile)
                .contains("[ -z \\\"${" + optionalVar + ":-}\\\" ] && unset " + optionalVar + ";");
        }

        String envExample = Files.readString(resolveRepoPath(".env.example"), StandardCharsets.UTF_8);
        assertThat(envExample)
            .contains("# RAG_SSE_TIMEOUT=120s")
            .contains("# RATE_LIMIT_REFRESH_PERIOD=1m")
            .contains("# RATE_LIMIT_REFRESH_IP_LIMIT=60")
            .doesNotContainPattern(Pattern.compile("(?m)^RAG_SSE_TIMEOUT="));
    }

    @Test
    void dockerfilesAndComposeEnforceFailClosedAndHardeningContracts() throws IOException {
        String frontendDockerfile = Files.readString(resolveRepoPath("frontend/Dockerfile"), StandardCharsets.UTF_8);
        assertThat(frontendDockerfile)
            .contains("ARG NEXT_PUBLIC_DEMO_ACCOUNTS=false")
            .doesNotContain("ARG NEXT_PUBLIC_DEMO_ACCOUNTS=true");

        String backendDockerfile = Files.readString(resolveRepoPath("backend/Dockerfile"), StandardCharsets.UTF_8);
        assertThat(backendDockerfile)
            .contains("./mvnw")
            .contains("-XX:MaxRAMPercentage=55.0")
            .contains("\\\"$@\\\"")
            .doesNotContain("-XX:+UseContainerSupport");

        String compose = Files.readString(resolveRepoPath("docker-compose.yml"), StandardCharsets.UTF_8);
        assertThat(compose)
            .contains("stop_grace_period: 35s")
            .contains("\"-O\", \"/dev/null\"")
            .contains("--maxmemory-policy")
            .contains("noeviction")
            .contains("192mb")
            .contains("NEXT_PUBLIC_DEMO_ACCOUNTS:-false")
            .contains("SERVER_FORWARD_HEADERS_STRATEGY: ${SERVER_FORWARD_HEADERS_STRATEGY:-none}")
            .contains("RAG_CACHE_MAX_L1_ENTRIES: ${RAG_CACHE_MAX_L1_ENTRIES:-2000}")
            .contains("${BIND_HOST:-127.0.0.1}:${POSTGRES_PORT:-5432}:5432")
            .contains("${BIND_HOST:-127.0.0.1}:${REDIS_PORT:-6380}:6379")
            .contains("${BIND_HOST:-127.0.0.1}:${MINIO_API_PORT:-9000}:9000")
            .contains("${BIND_HOST:-127.0.0.1}:${MINIO_CONSOLE_PORT:-9001}:9001")
            .contains("REDIS_PASSWORD: ${REDIS_PASSWORD:-}");

        String ciWorkflow = Files.readString(resolveRepoPath(".github/workflows/ci.yml"), StandardCharsets.UTF_8);
        assertThat(ciWorkflow)
            .contains("workflow_dispatch:")
            .contains("contents: read")
            .contains("security-hygiene:")
            .contains("backend-verify:")
            .contains("frontend-verify:")
            .contains("gitleaks/gitleaks-action@v2")
            .contains("grep -A1 -E '^\\s*dev-caller-fallback:\\s*$' backend/src/main/resources/application.yml | grep -Eq '^\\s*enabled:\\s*false\\s*$'")
            .doesNotContain("grep -Eq 'enabled:\\s*false' backend/src/main/resources/application.yml")
            .contains("./mvnw -B verify")
            .contains("node --test scripts/demo-scripts.test.mjs")
            .contains("NEXT_PUBLIC_DEMO_ACCOUNTS: 'false'");

        String applicationYml = Files.readString(
            resolveRepoPath("backend/src/main/resources/application.yml"),
            StandardCharsets.UTF_8
        );
        assertThat(applicationYml).containsPattern(
            Pattern.compile("(?m)^\\s*dev-caller-fallback:\\s*\\r?\\n\\s*enabled:\\s*false\\s*$")
        );

        String nextConfig = Files.readString(resolveRepoPath("frontend/next.config.mjs"), StandardCharsets.UTF_8);
        assertThat(nextConfig)
            .contains("X-Frame-Options")
            .contains("X-Content-Type-Options")
            .contains("Referrer-Policy")
            .contains("Permissions-Policy");

        List<String> backendDockerignore = Files.readAllLines(
            resolveRepoPath("backend/.dockerignore"),
            StandardCharsets.UTF_8
        );
        assertThat(backendDockerignore)
            .contains("**/.env", "**/.env.*", "**/*.log", "Dockerfile", ".dockerignore")
            .doesNotContain(".mvn/")
            .doesNotContain("mvnw");

        List<String> frontendDockerignore = Files.readAllLines(
            resolveRepoPath("frontend/.dockerignore"),
            StandardCharsets.UTF_8
        );
        assertThat(frontendDockerignore)
            .contains("**/.env", "**/.env.*", "**/*.log", "Dockerfile", ".dockerignore", "out/");
    }

    private static String extractServiceSection(String compose, String serviceName) {
        Pattern headerPattern = Pattern.compile("(?m)^  " + Pattern.quote(serviceName) + ":\\r?\\n");
        Matcher headerMatcher = headerPattern.matcher(compose);
        assertThat(headerMatcher.find()).as("Service section '%s' should exist", serviceName).isTrue();

        int sectionStart = headerMatcher.start();
        String afterHeader = compose.substring(headerMatcher.end());
        Matcher boundary = NEXT_TOP_LEVEL_OR_SERVICE.matcher(afterHeader);
        return boundary.find()
            ? compose.substring(sectionStart, headerMatcher.end() + boundary.start())
            : compose.substring(sectionStart);
    }

    private static Path resolveRepoPath(String relativeFromRoot) {
        Path fromBackendDir = Path.of("..").resolve(relativeFromRoot);
        if (Files.exists(fromBackendDir)) {
            return fromBackendDir;
        }
        return Path.of(relativeFromRoot);
    }
}
