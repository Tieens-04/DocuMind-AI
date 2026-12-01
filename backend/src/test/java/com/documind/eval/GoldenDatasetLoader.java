package com.documind.eval;

import com.documind.domain.enums.AccessLevel;
import com.documind.domain.enums.Role;
import com.documind.support.AbstractIntegrationTest;
import com.documind.support.SampleEnterpriseCorpusFactory;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Shared loader and Java 21 record schema for {@code eval/golden_dataset.json},
 * reused by both offline schema validation and the live {@code bge-m3} KPI benchmark.
 */
public final class GoldenDatasetLoader {

    private GoldenDatasetLoader() {
    }

    public static Path resolveDatasetPath() {
        Path fromRepoRoot = Path.of("eval", "golden_dataset.json");
        if (Files.exists(fromRepoRoot)) {
            return fromRepoRoot;
        }
        return Path.of("..", "eval", "golden_dataset.json");
    }

    public static Path resolveReportPath() {
        Path evalDir = Path.of("eval");
        if (Files.isDirectory(evalDir)) {
            return evalDir.resolve("BENCHMARK_REPORT.md");
        }
        return Path.of("..", "eval", "BENCHMARK_REPORT.md");
    }

    public static GoldenDataset load(ObjectMapper objectMapper) {
        Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        Path path = resolveDatasetPath();
        if (!Files.exists(path)) {
            throw new IllegalStateException("Missing Golden Dataset file at: " + path.toAbsolutePath());
        }
        try {
            return objectMapper.readValue(Files.readString(path), GoldenDataset.class);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to parse Golden Dataset: " + path.toAbsolutePath(), ex);
        }
    }

    public static String readRawJson() {
        Path path = resolveDatasetPath();
        if (!Files.exists(path)) {
            throw new IllegalStateException("Missing Golden Dataset file at: " + path.toAbsolutePath());
        }
        try {
            return Files.readString(path);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read Golden Dataset: " + path.toAbsolutePath(), ex);
        }
    }

    // Independent RBAC test oracle kept decoupled from production DocumentVisibilityPolicy/RbacVectorFilterFactory so tests avoid circular verification.
    public static boolean isCallerAuthorized(Role role, UUID callerDeptId, UUID docDeptId, AccessLevel docAccessLevel) {
        return switch (role) {
            case SYSTEM_ADMIN -> true;
            case DEPARTMENT_MANAGER -> docAccessLevel == AccessLevel.PUBLIC || callerDeptId.equals(docDeptId);
            case STANDARD_EMPLOYEE -> docAccessLevel == AccessLevel.PUBLIC
                || (docAccessLevel == AccessLevel.DEPARTMENT && callerDeptId.equals(docDeptId));
        };
    }

    public static String scopeKey(String role, String dept) {
        Role parsedRole = Role.valueOf(role);
        if (parsedRole == Role.SYSTEM_ADMIN) {
            return "SYSTEM_ADMIN:GLOBAL";
        }
        UUID deptId = SampleEnterpriseCorpusFactory.departmentIdForCode(dept);
        return parsedRole.name() + ":" + deptId;
    }

    public static String normalizeText(String text) {
        return AbstractIntegrationTest.normalizeNfcLower(text)
            .replaceAll("\\s+", " ")
            .trim();
    }

    public record GoldenDataset(
        String version,
        List<CorpusEntry> corpus,
        List<GoldenCase> cases,
        List<CacheWorkloadCase> cacheWorkloadPass2
    ) {
    }

    public record CorpusEntry(
        String key,
        String filename,
        String dept,
        String accessLevel,
        Integer pages
    ) {
    }

    public record GoldenCase(
        String id,
        String category,
        String role,
        String dept,
        String query,
        String expectedFile,
        Integer expectedPage,
        String expectedKeyPhrase,
        String forbiddenPhrase
    ) {
        public SampleEnterpriseCorpusFactory.EvalQueryCase toEvalQueryCase() {
            return new SampleEnterpriseCorpusFactory.EvalQueryCase(
                id, category, role, dept, query, expectedFile, expectedPage, expectedKeyPhrase, forbiddenPhrase
            );
        }
    }

    public record CacheWorkloadCase(
        String id,
        String category,
        String role,
        String dept,
        String query,
        String sourceCaseId,
        boolean expectCacheHit,
        boolean crossScope
    ) {
    }
}
