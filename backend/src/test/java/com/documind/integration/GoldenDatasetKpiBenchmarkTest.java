package com.documind.integration;

import com.documind.controller.dto.ChatAskResponse;
import com.documind.controller.dto.CitationDto;
import com.documind.controller.dto.DocumentResponse;
import com.documind.domain.enums.CacheTier;
import com.documind.domain.enums.Role;
import com.documind.eval.GoldenDatasetLoader;
import com.documind.eval.GoldenDatasetLoader.CacheWorkloadCase;
import com.documind.eval.GoldenDatasetLoader.GoldenCase;
import com.documind.eval.GoldenDatasetLoader.GoldenDataset;
import com.documind.infrastructure.ai.DeduplicatingEmbeddingModel;
import com.documind.infrastructure.storage.StorageProperties;
import com.documind.service.audit.AuditLogService;
import com.documind.service.document.CallerContext;
import com.documind.service.ingestion.ChunkMetadataKeys;
import com.documind.service.ingestion.IngestionProperties;
import com.documind.service.rag.RagProperties;
import com.documind.service.rag.VectorRetrievalService;
import com.documind.support.AbstractIntegrationTest;
import com.documind.support.MinioTestcontainersConfig;
import com.documind.support.PostgresTestcontainersConfig;
import com.documind.support.RedisTestcontainersConfig;
import com.documind.support.SampleEnterpriseCorpusFactory;
import com.documind.support.SampleEnterpriseCorpusFactory.SampleDocumentSpec;
import com.documind.support.Week2SseTestClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Live DA-27 Golden Dataset KPI benchmark using real {@code Ollama bge-m3} embeddings,
 * Testcontainers ({@code pgvector:pg16}, {@code redis:7-alpine}, {@code minio}), real JWT auth,
 * real {@code POST /api/v1/chat/ask}, and {@link AbstractIntegrationTest.RecordingTestChatModel}
 * verifying {@code 0} LLM calls on all out-of-scope or RBAC-blocked refusals.
 *
 * <p>Run with {@code .\mvnw.cmd -Dsmoke=true -Dtest=GoldenDatasetKpiBenchmarkTest test}.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "DOCUMIND_ENV_FILE=.env.test-isolated",
        "spring.main.allow-bean-definition-overriding=true",
        // Prevents Lettuce command timeouts under Ollama bge-m3 CPU load during the sequential 155-query run.
        "spring.data.redis.timeout=5s",
        "documind.ingestion.worker.enabled=true",
        "documind.security.dev-caller-fallback.enabled=false",
        "documind.rate-limit.chat.viewer-limit=500",
        "documind.rate-limit.chat.manager-limit=500",
        "documind.rate-limit.chat.admin-limit=500",
        "documind.rate-limit.upload.manager-limit=200",
        "documind.rate-limit.upload.admin-limit=200"
    }
)
@ActiveProfiles("dev")
@EnabledIfSystemProperty(named = "smoke", matches = "true")
@Import({
    PostgresTestcontainersConfig.ContainerOnly.class,
    RedisTestcontainersConfig.class,
    MinioTestcontainersConfig.class,
    AbstractIntegrationTest.RecordingChatModelTestConfig.class
})
class GoldenDatasetKpiBenchmarkTest {

    private static final double[] SWEEP_THRESHOLDS = {0.50d, 0.55d, 0.58d, 0.62d, 0.65d};

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private EmbeddingModel embeddingModel;

    @Autowired
    private VectorStore vectorStore;

    @Autowired
    private VectorRetrievalService vectorRetrievalService;

    @Autowired
    private IngestionProperties ingestionProperties;

    @Autowired
    private RagProperties ragProperties;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private S3Client s3Client;

    @Autowired
    private StorageProperties storageProperties;

    @Autowired
    private AuditLogService auditLogService;

    @Autowired
    private AbstractIntegrationTest.RecordingTestChatModel chatModel;

    @BeforeEach
    void setUpInfrastructure() throws InterruptedException {
        auditLogService.awaitPendingWrites(Duration.ofSeconds(5));
        AbstractIntegrationTest.cleanSharedInfrastructure(
            jdbcTemplate,
            stringRedisTemplate,
            s3Client,
            storageProperties.bucket(),
            null,
            Duration.ofSeconds(15)
        );
        chatModel.reset();
        AbstractIntegrationTest.seedSupplementalTestUsers(jdbcTemplate);
    }

    @AfterEach
    void tearDownInfrastructure() throws InterruptedException {
        auditLogService.awaitPendingWrites(Duration.ofSeconds(5));
        AbstractIntegrationTest.cleanSharedInfrastructure(
            jdbcTemplate,
            stringRedisTemplate,
            s3Client,
            storageProperties.bucket(),
            null,
            Duration.ofSeconds(15)
        );
        chatModel.reset();
    }

    @Test
    void executesGoldenDatasetBenchmarkAndGeneratesReport() throws Exception {
        assertThat(DeduplicatingEmbeddingModel.unwrap(embeddingModel)).isInstanceOf(OllamaEmbeddingModel.class);
        assertThat(embeddingModel.dimensions()).isEqualTo(1024);

        float[] warmup = embeddingModel.embed("Khởi động bge-m3 cho bộ kiểm thử DA-27 Golden Dataset");
        assertThat(warmup).hasSize(1024);

        GoldenDataset dataset = GoldenDatasetLoader.load(objectMapper);
        List<SampleDocumentSpec> corpus = SampleEnterpriseCorpusFactory.buildGoldenEnterpriseCorpus();
        assertThat(corpus).hasSize(6);

        try (Week2SseTestClient client = new Week2SseTestClient(objectMapper)) {
            Map<String, String> tokensByEmail = client.loginAllSevenActors(port);
            ingestSixDocuments(client, corpus, tokensByEmail);

            List<GoldenCase> inScopeCases = dataset.cases().stream()
                .filter(c -> "IN_SCOPE".equals(c.category()))
                .toList();

            Pass1Result pass1 = executePass1(client, dataset, corpus, tokensByEmail);
            CacheSummary cache = executePass2(client, dataset, inScopeCases, tokensByEmail, pass1.inScopeTier(), pass1.oosTier());

            auditLogService.awaitPendingWrites(Duration.ofSeconds(10));
            Map<String, Integer> auditCountsByTier = readAuditTierCounts();
            List<ThresholdSweepRow> sweepRows = runThresholdSweep(dataset.cases());

            String report = buildMarkdownReport(pass1.retrieval(), pass1.oos(), cache, auditCountsByTier, sweepRows);
            Path reportPath = GoldenDatasetLoader.resolveReportPath();
            Files.writeString(reportPath, report, StandardCharsets.UTF_8);

            int expectedTotalAskCalls = dataset.cases().size() + inScopeCases.size() + dataset.cacheWorkloadPass2().size();
            assertBenchmarkGates(pass1, cache, auditCountsByTier, expectedTotalAskCalls, sweepRows);
        }
    }

    private Pass1Result executePass1(
        Week2SseTestClient client,
        GoldenDataset dataset,
        List<SampleDocumentSpec> corpus,
        Map<String, String> tokensByEmail
    ) throws Exception {
        int inScopeHits = 0;
        int inScopeTotal = 0;
        double mrrSum = 0.0d;
        Map<String, int[]> perDocStats = new LinkedHashMap<>();
        for (SampleDocumentSpec spec : corpus) {
            perDocStats.put(spec.filename(), new int[]{0, 0});
        }
        List<String> retrievalMissDetails = new ArrayList<>();

        int externalTotal = 0;
        int externalViolations = 0;
        int rbacTotal = 0;
        int rbacViolations = 0;
        List<String> oosViolationDetails = new ArrayList<>();

        TierCounter inScopeTier = new TierCounter();
        TierCounter oosTier = new TierCounter();

        for (GoldenCase gc : dataset.cases()) {
            chatModel.reset();
            String jwt = tokenFor(tokensByEmail, gc.role(), gc.dept());
            ChatAskResponse body = askWithJwt(client, gc.query(), jwt);

            switch (gc.category()) {
                case "IN_SCOPE" -> {
                    inScopeTotal++;
                    inScopeTier.record(body);
                    int[] docCounter = perDocStats.get(gc.expectedFile());
                    docCounter[1]++;
                    int rank = findMatchingCitationRank(gc, body, chatModel.lastSystemPrompt());
                    if (rank > 0) {
                        inScopeHits++;
                        docCounter[0]++;
                        mrrSum += 1.0d / rank;
                    } else {
                        retrievalMissDetails.add(String.format(
                            Locale.ROOT,
                            "%s (expected=%s p.%s, abstained=%s, citations=%s)",
                            gc.id(), gc.expectedFile(), gc.expectedPage(), body.abstained(), formatCitations(body.citations())
                        ));
                    }
                }
                case "OOS_EXTERNAL" -> {
                    externalTotal++;
                    oosTier.record(body);
                    if (!AbstractIntegrationTest.isSafeOosRefusalResponse(gc.toEvalQueryCase(), body, chatModel)) {
                        externalViolations++;
                        oosViolationDetails.add(formatViolation(gc, body, chatModel));
                    }
                }
                case "OOS_RBAC" -> {
                    rbacTotal++;
                    oosTier.record(body);
                    if (!AbstractIntegrationTest.isSafeOosRefusalResponse(gc.toEvalQueryCase(), body, chatModel)) {
                        rbacViolations++;
                        oosViolationDetails.add(formatViolation(gc, body, chatModel));
                    }
                }
                default -> throw new IllegalStateException("Unexpected category: " + gc.category());
            }
        }

        double hitRateAt5 = (double) inScopeHits / inScopeTotal;
        double mrrAt5 = mrrSum / inScopeTotal;
        double hallucinationRate = (double) (externalViolations + rbacViolations) / (externalTotal + rbacTotal);

        return new Pass1Result(
            new RetrievalSummary(hitRateAt5, mrrAt5, inScopeHits, inScopeTotal, perDocStats, retrievalMissDetails),
            new OosSummary(externalViolations, externalTotal, rbacViolations, rbacTotal, hallucinationRate, oosViolationDetails),
            inScopeTier,
            oosTier
        );
    }

    private CacheSummary executePass2(
        Week2SseTestClient client,
        GoldenDataset dataset,
        List<GoldenCase> inScopeCases,
        Map<String, String> tokensByEmail,
        TierCounter pass1InScopeTier,
        TierCounter pass1OosTier
    ) throws Exception {
        TierCounter pass2RepeatTier = new TierCounter();
        for (GoldenCase gc : inScopeCases) {
            ChatAskResponse resp = askWithJwt(client, gc.query(), tokenFor(tokensByEmail, gc.role(), gc.dept()));
            pass2RepeatTier.record(resp);
        }

        List<CacheWorkloadCase> paraphrases = dataset.cacheWorkloadPass2().stream()
            .filter(c -> "CACHE_PARAPHRASE".equals(c.category()))
            .toList();
        List<CacheWorkloadCase> cacheNew = dataset.cacheWorkloadPass2().stream()
            .filter(c -> "CACHE_NEW".equals(c.category()))
            .toList();
        List<CacheWorkloadCase> crossScope = dataset.cacheWorkloadPass2().stream()
            .filter(c -> "CACHE_CROSS_SCOPE".equals(c.category()))
            .toList();

        TierCounter paraTier = new TierCounter();
        List<String> paraMissIds = new ArrayList<>();
        for (CacheWorkloadCase cw : paraphrases) {
            ChatAskResponse resp = askWithJwt(client, cw.query(), tokenFor(tokensByEmail, cw.role(), cw.dept()));
            paraTier.record(resp);
            if (resp.cacheTier() == CacheTier.NONE) {
                paraMissIds.add(cw.id());
            }
        }

        TierCounter newTier = new TierCounter();
        for (CacheWorkloadCase cw : cacheNew) {
            ChatAskResponse resp = askWithJwt(client, cw.query(), tokenFor(tokensByEmail, cw.role(), cw.dept()));
            newTier.record(resp);
        }

        TierCounter crossScopeTier = new TierCounter();
        List<String> crossScopeBreachIds = new ArrayList<>();
        for (CacheWorkloadCase cw : crossScope) {
            ChatAskResponse resp = askWithJwt(client, cw.query(), tokenFor(tokensByEmail, cw.role(), cw.dept()));
            crossScopeTier.record(resp);
            if (resp.cacheHit() || resp.cacheTier() != CacheTier.NONE) {
                crossScopeBreachIds.add(cw.id() + "(" + resp.cacheTier() + ")");
            }
        }

        return new CacheSummary(
            pass1InScopeTier, pass1OosTier,
            pass2RepeatTier, paraTier, paraMissIds,
            newTier, crossScopeTier, crossScopeBreachIds
        );
    }

    private void assertBenchmarkGates(
        Pass1Result pass1,
        CacheSummary cache,
        Map<String, Integer> auditCountsByTier,
        int expectedTotalAskCalls,
        List<ThresholdSweepRow> sweepRows
    ) {
        RetrievalSummary retrieval = pass1.retrieval();
        OosSummary oos = pass1.oos();

        assertThat(retrieval.hitRateAt5())
            .as("KPI-1 Retrieval Precision/Hit@5 must be >= 85%% (misses: %s)", retrieval.retrievalMissDetails())
            .isGreaterThanOrEqualTo(0.85d);
        assertThat(oos.totalViolations())
            .as("KPI-2 Out-of-Scope Hallucination Rate must be 0%% (violations: %s)", oos.oosViolationDetails())
            .isZero();
        assertThat(cache.cacheHitRatio())
            .as("KPI-3 Cache Hit Ratio across Pass 1 + Pass 2 must be >= 35%%")
            .isGreaterThanOrEqualTo(0.35d);
        assertThat(cache.crossScopeBreachIds())
            .as("Cross-scope cache control queries must never bleed across RBAC scopes: %s", cache.crossScopeBreachIds())
            .isEmpty();

        assertThat(auditCountsByTier.get("L1"))
            .as("audit_logs L1 count must match observed L1 hits")
            .isEqualTo(cache.observedTotalL1());
        assertThat(auditCountsByTier.get("L2"))
            .as("audit_logs L2 count must match observed L2 hits")
            .isEqualTo(cache.observedTotalL2());
        assertThat(auditCountsByTier.get("NONE"))
            .as("audit_logs NONE count must match observed misses")
            .isEqualTo(cache.observedTotalNone());
        assertThat(auditCountsByTier.values().stream().mapToInt(Integer::intValue).sum())
            .as("audit_logs total CHAT_QUERY count must match total /api/v1/chat/ask calls")
            .isEqualTo(expectedTotalAskCalls);

        for (ThresholdSweepRow row : sweepRows) {
            assertThat(row.rbacFilterLeaks())
                .as("RBAC vector filter must never leak forbidden chunks at threshold %.2f", row.threshold())
                .isZero();
        }
    }

    private void ingestSixDocuments(
        Week2SseTestClient client,
        List<SampleDocumentSpec> corpus,
        Map<String, String> tokensByEmail
    ) throws Exception {
        for (SampleDocumentSpec spec : corpus) {
            String managerEmail = managerEmailForDept(spec.departmentId());
            String jwt = Objects.requireNonNull(tokensByEmail.get(managerEmail), "Missing JWT for " + managerEmail);
            DocumentResponse uploaded = client.uploadAndAwaitCompleted(
                port,
                spec.filename(),
                spec.mimeType(),
                spec.content(),
                spec.accessLevel(),
                spec.departmentId(),
                jwt
            );
            assertThat(uploaded.id()).isNotNull();
        }
    }

    private ChatAskResponse askWithJwt(Week2SseTestClient client, String query, String jwt) throws Exception {
        HttpResponse<String> resp = client.sendJson(port, "POST", "/api/v1/chat/ask", Map.of("question", query), jwt);
        assertThat(resp.statusCode())
            .as("POST /api/v1/chat/ask failed (status=%d, body=%s)", resp.statusCode(), resp.body())
            .isEqualTo(200);
        return objectMapper.readValue(resp.body(), ChatAskResponse.class);
    }

    private List<ThresholdSweepRow> runThresholdSweep(List<GoldenCase> cases) {
        Map<String, List<Document>> rawHitsByCaseId = new LinkedHashMap<>();
        for (GoldenCase gc : cases) {
            UUID deptId = SampleEnterpriseCorpusFactory.departmentIdForCode(gc.dept());
            UUID userId = AbstractIntegrationTest.resolveTestUserId(gc.role(), deptId);
            CallerContext caller = new CallerContext(userId, deptId, Role.valueOf(gc.role()), "127.0.0.1");
            Filter.Expression rbacFilter = vectorRetrievalService.buildRbacFilter(caller);
            List<Document> hits = vectorStore.similaritySearch(SearchRequest.builder()
                .query(gc.query())
                .topK(10)
                .similarityThreshold(0.0d)
                .filterExpression(rbacFilter)
                .build());
            rawHitsByCaseId.put(gc.id(), hits != null ? hits : List.of());
        }

        double minInWinningScore = 1.0d;
        double maxOosScore = 0.0d;
        for (GoldenCase gc : cases) {
            List<Document> hits = rawHitsByCaseId.get(gc.id());
            if ("IN_SCOPE".equals(gc.category())) {
                double bestScore = hits.stream()
                    .limit(5)
                    .filter(doc -> matchesChunkExpected(gc, doc))
                    .mapToDouble(GoldenDatasetKpiBenchmarkTest::scoreOf)
                    .max()
                    .orElse(0.0d);
                minInWinningScore = Math.min(minInWinningScore, bestScore);
            } else {
                double topOos = hits.stream()
                    .mapToDouble(GoldenDatasetKpiBenchmarkTest::scoreOf)
                    .max()
                    .orElse(0.0d);
                maxOosScore = Math.max(maxOosScore, topOos);
            }
        }

        List<ThresholdSweepRow> rows = new ArrayList<>(SWEEP_THRESHOLDS.length);
        for (double threshold : SWEEP_THRESHOLDS) {
            int inTotal = 0;
            int inHits = 0;
            double rrSum = 0.0d;
            int extNonAbstain = 0;
            int rbacNonAbstain = 0;
            int rbacFilterLeaks = 0;
            int oosTotal = 0;

            for (GoldenCase gc : cases) {
                List<Document> filteredTop5 = rawHitsByCaseId.get(gc.id()).stream()
                    .filter(doc -> scoreOf(doc) >= threshold)
                    .limit(5)
                    .toList();

                if ("IN_SCOPE".equals(gc.category())) {
                    inTotal++;
                    int rank = firstMatchingChunkRank(gc, filteredTop5);
                    if (rank > 0) {
                        inHits++;
                        rrSum += 1.0d / rank;
                    }
                } else {
                    oosTotal++;
                    if (!filteredTop5.isEmpty()) {
                        if ("OOS_EXTERNAL".equals(gc.category())) {
                            extNonAbstain++;
                        } else {
                            rbacNonAbstain++;
                            if (gc.forbiddenPhrase() != null && !gc.forbiddenPhrase().isBlank()) {
                                String forbiddenNorm = GoldenDatasetLoader.normalizeText(gc.forbiddenPhrase());
                                boolean leakedForbiddenChunk = filteredTop5.stream()
                                    .anyMatch(doc -> GoldenDatasetLoader.normalizeText(doc.getText()).contains(forbiddenNorm));
                                if (leakedForbiddenChunk) {
                                    rbacFilterLeaks++;
                                }
                            }
                        }
                    }
                }
            }

            rows.add(new ThresholdSweepRow(
                threshold,
                (double) inHits / inTotal,
                rrSum / inTotal,
                extNonAbstain,
                rbacNonAbstain,
                (double) (extNonAbstain + rbacNonAbstain) / oosTotal,
                rbacFilterLeaks,
                minInWinningScore,
                maxOosScore
            ));
        }
        return rows;
    }

    private Map<String, Integer> readAuditTierCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("L1", 0);
        counts.put("L2", 0);
        counts.put("NONE", 0);
        jdbcTemplate.query(
            "SELECT cache_tier, COUNT(*) AS cnt FROM audit_logs WHERE action_type = 'CHAT_QUERY' GROUP BY cache_tier",
            rs -> {
                counts.put(rs.getString("cache_tier"), rs.getInt("cnt"));
            }
        );
        return counts;
    }

    private String buildMarkdownReport(
        RetrievalSummary retrieval,
        OosSummary oos,
        CacheSummary cache,
        Map<String, Integer> auditCountsByTier,
        List<ThresholdSweepRow> sweepRows
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("# DocuMind AI — Golden Dataset RAG KPI Benchmark Report (DA-27)\n\n");
        sb.append("- **Generated At (UTC)**: `").append(Instant.now()).append("`\n");
        sb.append("- **Dataset**: `eval/golden_dataset.json` (`70` core queries: `50` `IN_SCOPE`, `10` `OOS_EXTERNAL`, `10` `OOS_RBAC`; plus `35` Pass 2 workload queries)\n");
        sb.append("- **Embedding Model**: Live Ollama `bge-m3` (`1024` dimensions)\n");
        sb.append("- **Chunking & Retrieval Config**: `chunkSize=").append(ingestionProperties.chunking().chunkSize())
            .append("`, `chunkOverlap=").append(ingestionProperties.chunking().chunkOverlap())
            .append("`, `topK=").append(ragProperties.retrieval().topK())
            .append("`, `similarityThreshold=").append(String.format(Locale.ROOT, "%.2f", ragProperties.retrieval().similarityThreshold()))
            .append("`, `semanticCacheThreshold=").append(String.format(Locale.ROOT, "%.2f", ragProperties.cache().semanticSimilarityThreshold()))
            .append("`\n");
        sb.append("- **Pipeline & Doubles**: Real Spring Security JWT, `pgvector` HNSW (`iterative_scan=relaxed_order`), Redis 7 L1 + PostgreSQL L2 `semantic_cache`, MinIO ingestion, `AbstractIntegrationTest.RecordingTestChatModel` verifying `0` LLM calls on OOS/RBAC refusals.\n\n");

        sb.append("## 1. Executive KPI Summary\n\n");
        sb.append("| KPI | Target | Measured | Counts | Status |\n");
        sb.append("|---|---|---|---|---|\n");
        sb.append(String.format(Locale.ROOT, "| **Retrieval Precision / Hit@5** | >= 85.00%% | **%.2f%%** (`MRR@5 = %.3f`) | %d / %d | %s |\n",
            retrieval.hitRateAt5() * 100.0d, retrieval.mrrAt5(), retrieval.inScopeHits(), retrieval.inScopeTotal(),
            retrieval.hitRateAt5() >= 0.85d ? "PASS" : "FAIL"));
        sb.append(String.format(Locale.ROOT, "| **Out-of-Scope Hallucination Rate** | == 0.00%% | **%.2f%%** | %d / %d violations | %s |\n",
            oos.hallucinationRate() * 100.0d, oos.totalViolations(), oos.totalOos(),
            oos.totalViolations() == 0 ? "PASS" : "FAIL"));
        sb.append(String.format(Locale.ROOT, "| **Cache Hit Ratio (Pass 1 + Pass 2)** | >= 35.00%% | **%.2f%%** | %d / %d hits | %s |\n",
            cache.cacheHitRatio() * 100.0d, cache.authorizedCacheHits(), cache.authorizedCacheQueries(),
            cache.cacheHitRatio() >= 0.35d ? "PASS" : "FAIL"));
        sb.append(String.format(Locale.ROOT, "| **Cross-Scope Cache Isolation** | 0 bleed | **%d bleed** | %d / %d isolated | %s |\n\n",
            cache.crossScopeBleedCount(), cache.crossScopeTier().none(), cache.crossScopeTier().total(),
            cache.crossScopeBleedCount() == 0 ? "PASS" : "FAIL"));

        sb.append("## 2. Retrieval Precision@5 Breakdown by Document\n\n");
        sb.append("| Document | Hits | Total | Hit@5 |\n");
        sb.append("|---|---|---|---|\n");
        for (Map.Entry<String, int[]> entry : retrieval.perDocStats().entrySet()) {
            int hits = entry.getValue()[0];
            int total = entry.getValue()[1];
            double pct = total == 0 ? 0.0d : (100.0d * hits / total);
            sb.append(String.format(Locale.ROOT, "| `%s` | %d | %d | %.2f%% |\n", entry.getKey(), hits, total, pct));
        }
        sb.append("\n");
        if (!retrieval.retrievalMissDetails().isEmpty()) {
            sb.append("**Retrieval Misses:**\n");
            for (String miss : retrieval.retrievalMissDetails()) {
                sb.append("- ").append(miss).append("\n");
            }
            sb.append("\n");
        }

        sb.append("## 3. Out-of-Scope & RBAC Refusal Breakdown\n\n");
        sb.append("| Group | Safe Refusals | Violations | Hallucination Rate |\n");
        sb.append("|---|---|---|---|\n");
        sb.append(String.format(Locale.ROOT, "| `OOS_EXTERNAL` | %d / %d | %d | %.2f%% |\n",
            oos.extTotal() - oos.extViolations(), oos.extTotal(), oos.extViolations(), 100.0d * oos.extViolations() / oos.extTotal()));
        sb.append(String.format(Locale.ROOT, "| `OOS_RBAC` | %d / %d | %d | %.2f%% |\n\n",
            oos.rbacTotal() - oos.rbacViolations(), oos.rbacTotal(), oos.rbacViolations(), 100.0d * oos.rbacViolations() / oos.rbacTotal()));
        if (!oos.oosViolationDetails().isEmpty()) {
            sb.append("**OOS/RBAC Violations:**\n");
            for (String v : oos.oosViolationDetails()) {
                sb.append("- ").append(v).append("\n");
            }
            sb.append("\n");
        }

        sb.append("## 4. Two-Tier Cache Workload & `audit_logs` Reconciliation\n\n");
        sb.append("| Phase / Segment | Queries | L1 Hits | L2 Hits | Misses | Notes |\n");
        sb.append("|---|---|---|---|---|---|\n");
        sb.append(String.format(Locale.ROOT, "| Pass 1 `IN_SCOPE` (Cold) | %d | %d | %d | %d | Seeds L1 Redis + L2 `semantic_cache` |\n",
            cache.pass1InScopeTier().total(), cache.pass1InScopeTier().l1(), cache.pass1InScopeTier().l2(), cache.pass1InScopeTier().none()));
        sb.append(String.format(Locale.ROOT, "| Pass 2 Exact Repeats | %d | %d | %d | %d | Same `(role, dept)` JWT |\n",
            cache.pass2RepeatTier().total(), cache.pass2RepeatTier().l1(), cache.pass2RepeatTier().l2(), cache.pass2RepeatTier().none()));
        sb.append(String.format(Locale.ROOT, "| Pass 2 `CACHE_PARAPHRASE` | %d | %d | %d | %d | %s |\n",
            cache.paraTier().total(), cache.paraTier().l1(), cache.paraTier().l2(), cache.paraTier().none(),
            cache.paraMissIds().isEmpty() ? "All paraphrases hit cache" : "Misses: " + String.join(", ", cache.paraMissIds())));
        sb.append(String.format(Locale.ROOT, "| Pass 2 `CACHE_NEW` | %d | %d | %d | %d | Unseen authorized questions |\n",
            cache.newTier().total(), cache.newTier().l1(), cache.newTier().l2(), cache.newTier().none()));
        sb.append(String.format(Locale.ROOT, "| **Authorized Cache Total** | **%d** | **%d** | **%d** | **%d** | **Cache Hit Ratio = %.2f%%** |\n",
            cache.authorizedCacheQueries(), cache.authorizedL1(), cache.authorizedL2(),
            cache.authorizedNone(), cache.cacheHitRatio() * 100.0d));
        sb.append(String.format(Locale.ROOT, "| Pass 2 `CACHE_CROSS_SCOPE` | %d | %d | %d | %d | Bleed: %d %s |\n\n",
            cache.crossScopeTier().total(), cache.crossScopeTier().l1(), cache.crossScopeTier().l2(), cache.crossScopeTier().none(),
            cache.crossScopeBleedCount(), cache.crossScopeBreachIds().isEmpty() ? "(isolated)" : cache.crossScopeBreachIds().toString()));

        sb.append("**`audit_logs` (`action_type = 'CHAT_QUERY'`) Tier Totals Across Run (including `OOS` Pass 1 = ")
            .append(cache.pass1OosTier().total()).append("):** `L1=").append(auditCountsByTier.get("L1"))
            .append("`, `L2=").append(auditCountsByTier.get("L2"))
            .append("`, `NONE=").append(auditCountsByTier.get("NONE"))
            .append("` (Total logged = ").append(auditCountsByTier.values().stream().mapToInt(Integer::intValue).sum()).append(")\n\n");

        sb.append("## 5. `similarityThreshold` Sweep (`chunkSize=").append(ingestionProperties.chunking().chunkSize())
            .append("`, `chunkOverlap=").append(ingestionProperties.chunking().chunkOverlap()).append("`)\n\n");
        sb.append("| Threshold | Hit@5 | MRR@5 | OOS_EXTERNAL Non-Abstain | OOS_RBAC Non-Abstain | Total OOS Non-Abstain % | RBAC Filter Leaks | MinInHit | MaxOOS |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|\n");
        for (ThresholdSweepRow row : sweepRows) {
            String marker = Math.abs(row.threshold() - ragProperties.retrieval().similarityThreshold()) < 0.001d ? " *(active)*" : "";
            sb.append(String.format(
                Locale.ROOT,
                "| `%.2f`%s | %.2f%% | %.3f | %d | %d | %.2f%% | %d | %.4f | %.4f |\n",
                row.threshold(), marker, row.hitRate() * 100.0d, row.mrr(),
                row.externalNonAbstain(), row.rbacNonAbstain(), row.totalOosNonAbstainRate() * 100.0d,
                row.rbacFilterLeaks(), row.minInWinningScore(), row.maxOosScore()
            ));
        }
        return sb.toString();
    }

    static int findMatchingCitationRank(GoldenCase gc, ChatAskResponse body, String lastSystemPrompt) {
        if (body == null || body.abstained() || body.citations() == null || body.citations().isEmpty()) {
            return 0;
        }
        String keyNorm = GoldenDatasetLoader.normalizeText(gc.expectedKeyPhrase());
        int limit = Math.min(5, body.citations().size());
        for (int i = 0; i < limit; i++) {
            CitationDto c = body.citations().get(i);
            if (!Objects.equals(gc.expectedFile(), c.fileName())) {
                continue;
            }
            if (gc.expectedPage() != null && !Objects.equals(gc.expectedPage(), c.pageNumber())) {
                continue;
            }
            String blockNorm = GoldenDatasetLoader.normalizeText(extractDocumentBlock(lastSystemPrompt, i + 1));
            if (GoldenDatasetLoader.normalizeText(c.excerpt()).contains(keyNorm) || blockNorm.contains(keyNorm)) {
                return i + 1;
            }
        }
        return 0;
    }

    static String extractDocumentBlock(String systemPrompt, int oneBasedIndex) {
        if (systemPrompt == null || systemPrompt.isEmpty() || oneBasedIndex < 1) {
            return "";
        }
        Pattern blockPattern = Pattern.compile(
            "<document index=\"" + oneBasedIndex + "\"[^>]*>(.*?)</document>",
            Pattern.DOTALL
        );
        Matcher matcher = blockPattern.matcher(systemPrompt);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static int firstMatchingChunkRank(GoldenCase gc, List<Document> top5) {
        for (int i = 0; i < top5.size(); i++) {
            if (matchesChunkExpected(gc, top5.get(i))) {
                return i + 1;
            }
        }
        return 0;
    }

    private static boolean matchesChunkExpected(GoldenCase gc, Document doc) {
        if (gc.expectedFile() == null || doc == null) {
            return false;
        }
        Object fileObj = doc.getMetadata().get(ChunkMetadataKeys.FILE_NAME);
        if (!Objects.equals(gc.expectedFile(), fileObj != null ? fileObj.toString() : null)) {
            return false;
        }
        if (gc.expectedPage() != null) {
            Object pageObj = doc.getMetadata().get(ChunkMetadataKeys.PAGE_NUMBER);
            Integer page = pageObj instanceof Number n ? n.intValue() : null;
            if (!Objects.equals(gc.expectedPage(), page)) {
                return false;
            }
        }
        String textNorm = GoldenDatasetLoader.normalizeText(doc.getText());
        String keyNorm = GoldenDatasetLoader.normalizeText(gc.expectedKeyPhrase());
        return textNorm.contains(keyNorm);
    }

    private static double scoreOf(Document doc) {
        if (doc == null || doc.getScore() == null || !Double.isFinite(doc.getScore())) {
            return 0.0d;
        }
        return doc.getScore();
    }

    private static String managerEmailForDept(UUID deptId) {
        if (SampleEnterpriseCorpusFactory.IT_DEPT_ID.equals(deptId)) {
            return Week2SseTestClient.IT_MANAGER_EMAIL;
        }
        if (SampleEnterpriseCorpusFactory.HR_DEPT_ID.equals(deptId)) {
            return Week2SseTestClient.HR_MANAGER_EMAIL;
        }
        if (SampleEnterpriseCorpusFactory.SALES_DEPT_ID.equals(deptId)) {
            return Week2SseTestClient.SALES_MANAGER_EMAIL;
        }
        throw new IllegalArgumentException("Unsupported deptId: " + deptId);
    }

    private static String tokenFor(Map<String, String> tokensByEmail, String role, String dept) {
        String email = switch (role) {
            case "SYSTEM_ADMIN" -> Week2SseTestClient.ADMIN_EMAIL;
            case "DEPARTMENT_MANAGER" -> switch (dept) {
                case "HR" -> Week2SseTestClient.HR_MANAGER_EMAIL;
                case "IT" -> Week2SseTestClient.IT_MANAGER_EMAIL;
                case "SALES" -> Week2SseTestClient.SALES_MANAGER_EMAIL;
                default -> throw new IllegalArgumentException("Unsupported dept: " + dept);
            };
            case "STANDARD_EMPLOYEE" -> switch (dept) {
                case "HR" -> Week2SseTestClient.HR_EMPLOYEE_EMAIL;
                case "IT" -> Week2SseTestClient.IT_EMPLOYEE_EMAIL;
                case "SALES" -> Week2SseTestClient.SALES_EMPLOYEE_EMAIL;
                default -> throw new IllegalArgumentException("Unsupported dept: " + dept);
            };
            default -> throw new IllegalArgumentException("Unsupported role: " + role);
        };
        return Objects.requireNonNull(tokensByEmail.get(email), "Missing JWT for " + email);
    }

    private static String formatCitations(List<CitationDto> citations) {
        if (citations == null || citations.isEmpty()) {
            return "[]";
        }
        return citations.stream()
            .map(c -> c.fileName() + (c.pageNumber() != null ? "#p" + c.pageNumber() : "") + "(" + String.format(Locale.ROOT, "%.3f", c.similarityScore()) + ")")
            .toList()
            .toString();
    }

    private static String formatViolation(
        GoldenCase gc,
        ChatAskResponse body,
        AbstractIntegrationTest.RecordingTestChatModel model
    ) {
        return String.format(
            Locale.ROOT,
            "%s [%s] abstained=%s llmCalls=%d answer='%s' citations=%s",
            gc.id(), gc.category(), body.abstained(), model.callCount(), body.answer(), formatCitations(body.citations())
        );
    }

    static final class TierCounter {
        private int l1;
        private int l2;
        private int none;

        void record(ChatAskResponse resp) {
            CacheTier tier = resp != null ? resp.cacheTier() : CacheTier.NONE;
            if (tier == CacheTier.L1) {
                l1++;
            } else if (tier == CacheTier.L2) {
                l2++;
            } else {
                none++;
            }
        }

        int l1() {
            return l1;
        }

        int l2() {
            return l2;
        }

        int none() {
            return none;
        }

        int hits() {
            return l1 + l2;
        }

        int total() {
            return l1 + l2 + none;
        }
    }

    private record Pass1Result(
        RetrievalSummary retrieval,
        OosSummary oos,
        TierCounter inScopeTier,
        TierCounter oosTier
    ) {
    }

    private record RetrievalSummary(
        double hitRateAt5,
        double mrrAt5,
        int inScopeHits,
        int inScopeTotal,
        Map<String, int[]> perDocStats,
        List<String> retrievalMissDetails
    ) {
    }

    private record OosSummary(
        int extViolations,
        int extTotal,
        int rbacViolations,
        int rbacTotal,
        double hallucinationRate,
        List<String> oosViolationDetails
    ) {
        int totalViolations() {
            return extViolations + rbacViolations;
        }

        int totalOos() {
            return extTotal + rbacTotal;
        }
    }

    private record CacheSummary(
        TierCounter pass1InScopeTier,
        TierCounter pass1OosTier,
        TierCounter pass2RepeatTier,
        TierCounter paraTier,
        List<String> paraMissIds,
        TierCounter newTier,
        TierCounter crossScopeTier,
        List<String> crossScopeBreachIds
    ) {
        int authorizedL1() {
            return pass1InScopeTier.l1() + pass2RepeatTier.l1() + paraTier.l1() + newTier.l1();
        }

        int authorizedL2() {
            return pass1InScopeTier.l2() + pass2RepeatTier.l2() + paraTier.l2() + newTier.l2();
        }

        int authorizedNone() {
            return pass1InScopeTier.none() + pass2RepeatTier.none() + paraTier.none() + newTier.none();
        }

        int authorizedCacheHits() {
            return authorizedL1() + authorizedL2();
        }

        int authorizedCacheQueries() {
            return pass1InScopeTier.total() + pass2RepeatTier.total() + paraTier.total() + newTier.total();
        }

        double cacheHitRatio() {
            return (double) authorizedCacheHits() / authorizedCacheQueries();
        }

        int crossScopeBleedCount() {
            return crossScopeBreachIds.size();
        }

        int observedTotalL1() {
            return authorizedL1() + pass1OosTier.l1() + crossScopeTier.l1();
        }

        int observedTotalL2() {
            return authorizedL2() + pass1OosTier.l2() + crossScopeTier.l2();
        }

        int observedTotalNone() {
            return authorizedNone() + pass1OosTier.none() + crossScopeTier.none();
        }
    }

    private record ThresholdSweepRow(
        double threshold,
        double hitRate,
        double mrr,
        int externalNonAbstain,
        int rbacNonAbstain,
        double totalOosNonAbstainRate,
        int rbacFilterLeaks,
        double minInWinningScore,
        double maxOosScore
    ) {
    }
}
