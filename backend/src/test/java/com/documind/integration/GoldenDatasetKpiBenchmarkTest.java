package com.documind.integration;

import com.documind.controller.dto.ChatAskResponse;
import com.documind.controller.dto.CitationDto;
import com.documind.controller.dto.DocumentResponse;
import com.documind.domain.enums.AccessLevel;
import com.documind.domain.enums.CacheTier;
import com.documind.domain.enums.Role;
import com.documind.eval.GoldenDatasetLoader;
import com.documind.eval.GoldenDatasetLoader.CacheWorkloadCase;
import com.documind.eval.GoldenDatasetLoader.GoldenCase;
import com.documind.eval.GoldenDatasetLoader.GoldenDataset;
import com.documind.infrastructure.ai.DeduplicatingEmbeddingModel;
import com.documind.infrastructure.security.CustomUserDetails;
import com.documind.infrastructure.security.DocumentPreviewTokenService;
import com.documind.infrastructure.storage.StorageProperties;
import com.documind.repository.DocumentRepository;
import com.documind.service.audit.AuditLogService;
import com.documind.service.document.CallerContext;
import com.documind.service.ingestion.ChunkMetadataKeys;
import com.documind.service.ingestion.IngestionProperties;
import com.documind.service.rag.RagProperties;
import com.documind.service.rag.RbacVectorFilterFactory;
import com.documind.service.rag.RetrievedChunk;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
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
    private ObjectProvider<VectorStore> vectorStoreProvider;

    @Autowired
    private ObjectProvider<DocumentRepository> documentRepositoryProvider;

    @Autowired
    private DocumentPreviewTokenService previewTokenService;

    @Autowired
    private RbacVectorFilterFactory rbacVectorFilterFactory;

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

            VectorRetrievalService vectorOnlyService = createVectorOnlyService();
            ModeComparison goldenComparison = compareGoldenDataset(dataset.cases(), vectorOnlyService);
            ExactCodeComparison exactCodeComparison = runExactCodeComparison(client, tokensByEmail, vectorOnlyService);

            String report = buildMarkdownReport(
                pass1.retrieval(), pass1.oos(), cache, auditCountsByTier, sweepRows, goldenComparison, exactCodeComparison
            );
            Path reportPath = GoldenDatasetLoader.resolveReportPath();
            Files.writeString(reportPath, report, StandardCharsets.UTF_8);

            int expectedTotalAskCalls = dataset.cases().size() + inScopeCases.size() + dataset.cacheWorkloadPass2().size();
            assertBenchmarkGates(pass1, cache, auditCountsByTier, expectedTotalAskCalls, sweepRows, goldenComparison, exactCodeComparison);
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
        List<ThresholdSweepRow> sweepRows,
        ModeComparison goldenComparison,
        ExactCodeComparison exactCodeComparison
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

        assertThat(goldenComparison.hybrid().oosViolations())
            .as("Hybrid RRF must keep 0%% OOS hallucinations on Golden Dataset")
            .isZero();
        assertThat(goldenComparison.hybrid().hitRateAt5())
            .as("Hybrid RRF Golden Hit@5 must be >= Vector-Only Hit@5")
            .isGreaterThanOrEqualTo(goldenComparison.vectorOnly().hitRateAt5());
        assertThat(exactCodeComparison.hybrid().hits())
            .as("Hybrid RRF must retrieve all Exact-Code cases (misses: %s)", exactCodeComparison.hybridMissIds())
            .isEqualTo(exactCodeComparison.hybrid().total());
        assertThat(exactCodeComparison.hybrid().oosViolations())
            .as("Hybrid RRF must block all Exact-Code OOS/RBAC cases (violations: %s)", exactCodeComparison.hybridOosViolationIds())
            .isZero();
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
        List<ThresholdSweepRow> sweepRows,
        ModeComparison goldenComparison,
        ExactCodeComparison exactCodeComparison
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("# DocuMind AI — Golden Dataset RAG KPI Benchmark Report (DA-28 Hybrid RRF)\n\n");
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
        sb.append(String.format(Locale.ROOT, "| **Hit@5 (Precision@5 proxy)** | >= 85.00%% | **%.2f%%** (`MRR@5 = %.3f`) | %d / %d | %s |\n",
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

        sb.append("## 2. Retrieval Hit@5 Breakdown by Document\n\n");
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

        sb.append("\n## 6. Vector-Only vs Hybrid RRF Comparison (DA-28)\n\n");
        sb.append("| Suite | Mode | Hit@5 | MRR@5 | Hits / Total | OOS & RBAC Violations |\n");
        sb.append("|---|---|---|---|---|---|\n");
        sb.append(String.format(
            Locale.ROOT,
            "| Golden Dataset (`70` queries: `50` IN + `20` OOS) | Vector-Only (`hybrid=false`) | %.2f%% | %.3f | %d / %d | %d / %d |\n",
            goldenComparison.vectorOnly().hitRateAt5() * 100.0d, goldenComparison.vectorOnly().mrrAt5(),
            goldenComparison.vectorOnly().hits(), goldenComparison.vectorOnly().total(),
            goldenComparison.vectorOnly().oosViolations(), goldenComparison.vectorOnly().oosTotal()
        ));
        sb.append(String.format(
            Locale.ROOT,
            "| Golden Dataset (`70` queries: `50` IN + `20` OOS) | **Hybrid RRF (`k=%d`, Triple-Gate)** | **%.2f%%** | **%.3f** | **%d / %d** | **%d / %d** |\n",
            ragProperties.retrieval().hybrid().rrfK(),
            goldenComparison.hybrid().hitRateAt5() * 100.0d, goldenComparison.hybrid().mrrAt5(),
            goldenComparison.hybrid().hits(), goldenComparison.hybrid().total(),
            goldenComparison.hybrid().oosViolations(), goldenComparison.hybrid().oosTotal()
        ));
        sb.append(String.format(
            Locale.ROOT,
            "| Exact-Code & Clause Suite (`%d` queries: `%d` IN + `%d` OOS/RBAC) | Vector-Only (`hybrid=false`) | %.2f%% | %.3f | %d / %d | %d / %d |\n",
            exactCodeComparison.totalQueries(), exactCodeComparison.vectorOnly().total(), exactCodeComparison.vectorOnly().oosTotal(),
            exactCodeComparison.vectorOnly().hitRateAt5() * 100.0d, exactCodeComparison.vectorOnly().mrrAt5(),
            exactCodeComparison.vectorOnly().hits(), exactCodeComparison.vectorOnly().total(),
            exactCodeComparison.vectorOnly().oosViolations(), exactCodeComparison.vectorOnly().oosTotal()
        ));
        sb.append(String.format(
            Locale.ROOT,
            "| Exact-Code & Clause Suite (`%d` queries: `%d` IN + `%d` OOS/RBAC) | **Hybrid RRF (`k=%d`, Triple-Gate)** | **%.2f%%** | **%.3f** | **%d / %d** | **%d / %d** |\n",
            exactCodeComparison.totalQueries(), exactCodeComparison.hybrid().total(), exactCodeComparison.hybrid().oosTotal(),
            ragProperties.retrieval().hybrid().rrfK(),
            exactCodeComparison.hybrid().hitRateAt5() * 100.0d, exactCodeComparison.hybrid().mrrAt5(),
            exactCodeComparison.hybrid().hits(), exactCodeComparison.hybrid().total(),
            exactCodeComparison.hybrid().oosViolations(), exactCodeComparison.hybrid().oosTotal()
        ));
        if (!exactCodeComparison.vectorOnlyMissIds().isEmpty()) {
            sb.append("\n- **Vector-Only Exact-Code Misses:** `")
                .append(String.join("`, `", exactCodeComparison.vectorOnlyMissIds())).append("`\n");
        }
        sb.append("- **Methodology Disclosure:** Retrieval metric reports `Hit@5` (rank of first matching chunk in top-5, used as Precision@5 proxy). Gate 3 rescue defaults (`minMatchedTerms=")
            .append(ragProperties.retrieval().hybrid().rescueMinMatchedTerms())
            .append("`, `minTermCoverage=")
            .append(String.format(Locale.ROOT, "%.2f", ragProperties.retrieval().hybrid().rescueMinTermCoverage()))
            .append("`) were tuned on the 70-query Golden Dataset; FTS-only citation `similarityScore` is normalized lexical rank `[0.80, 0.99]` rather than raw cosine.\n");
        return sb.toString();
    }

    private VectorRetrievalService createVectorOnlyService() {
        RagProperties.RetrievalProperties base = ragProperties.retrieval();
        RagProperties vectorOnlyProps = new RagProperties(
            new RagProperties.RetrievalProperties(
                base.topK(),
                base.similarityThreshold(),
                base.overfetchMultiplier(),
                base.maxExcerptChars(),
                new RagProperties.HybridProperties(
                    false,
                    base.hybrid().rrfK(),
                    base.hybrid().ftsCandidateMultiplier(),
                    base.hybrid().rescueVectorThreshold(),
                    base.hybrid().rescueMinMatchedTerms(),
                    base.hybrid().rescueMinTermCoverage()
                )
            ),
            ragProperties.llm(),
            ragProperties.memory(),
            ragProperties.sse(),
            ragProperties.cache()
        );
        return new VectorRetrievalService(
            vectorStoreProvider,
            documentRepositoryProvider,
            previewTokenService,
            rbacVectorFilterFactory,
            vectorOnlyProps
        );
    }

    private ModeComparison compareGoldenDataset(List<GoldenCase> cases, VectorRetrievalService vectorOnlyService) {
        ModeMetrics vectorMetrics = evaluateGoldenMode(cases, vectorOnlyService);
        ModeMetrics hybridMetrics = evaluateGoldenMode(cases, vectorRetrievalService);
        return new ModeComparison(vectorMetrics, hybridMetrics);
    }

    private ModeMetrics evaluateGoldenMode(List<GoldenCase> cases, VectorRetrievalService service) {
        int inHits = 0;
        int inTotal = 0;
        double rrSum = 0.0d;
        int oosViolations = 0;
        int oosTotal = 0;
        for (GoldenCase gc : cases) {
            CallerContext caller = setJwtSecurityContext(gc.role(), gc.dept());
            try {
                List<RetrievedChunk> chunks = service.retrieve(gc.query(), caller);
                if ("IN_SCOPE".equals(gc.category())) {
                    inTotal++;
                    int rank = findMatchingRetrievedChunkRank(gc.expectedFile(), gc.expectedPage(), gc.expectedKeyPhrase(), chunks);
                    if (rank > 0) {
                        inHits++;
                        rrSum += 1.0d / rank;
                    }
                } else {
                    oosTotal++;
                    if (!chunks.isEmpty()) {
                        oosViolations++;
                    }
                }
            } finally {
                SecurityContextHolder.clearContext();
            }
        }
        return new ModeMetrics(
            inTotal == 0 ? 0.0d : (double) inHits / inTotal,
            inTotal == 0 ? 0.0d : rrSum / inTotal,
            inHits,
            inTotal,
            oosViolations,
            oosTotal
        );
    }

    private ExactCodeComparison runExactCodeComparison(
        Week2SseTestClient client,
        Map<String, String> tokensByEmail,
        VectorRetrievalService vectorOnlyService
    ) throws Exception {
        String itMgrJwt = Objects.requireNonNull(tokensByEmail.get(Week2SseTestClient.IT_MANAGER_EMAIL));
        String sopContent = """
            # Quy chế Vận hành & Xử lý Sự cố CNTT 2026

            - Mã quy trình SOP-IT-2026: Khi cụm dịch vụ gặp sự cố nghiêm trọng, kỹ sư trực ca kích hoạt kịch bản dr-failover-v2 trên vùng dự phòng trong vòng 15 phút.
            - Quyết định QĐ-HR-2026/08: Phụ cấp trực chiến SRE ngoài giờ cuối tuần được ấn định ở mức 600.000 VNĐ cho mỗi ca trực hoàn chỉnh.
            - Điều 4.2: Mọi thay đổi cấu hình tường lửa sản xuất phải có phiếu phê duyệt CAB hợp lệ trước khi triển khai.
            """;
        client.uploadAndAwaitCompleted(
            port,
            "it-sop-operations-2026.md",
            "text/markdown",
            sopContent.getBytes(StandardCharsets.UTF_8),
            AccessLevel.DEPARTMENT,
            SampleEnterpriseCorpusFactory.IT_DEPT_ID,
            itMgrJwt
        );
        String firewallContent = """
            # Quy định Thay đổi Cấu hình Tường lửa Sản xuất (IT)

            - Điều 4.2: Mọi thay đổi cấu hình tường lửa sản xuất phải có phiếu phê duyệt CAB hợp lệ trước khi triển khai và ghi nhật ký kiểm toán đầy đủ.
            """;
        client.uploadAndAwaitCompleted(
            port,
            "it-firewall-change-policy-2026.md",
            "text/markdown",
            firewallContent.getBytes(StandardCharsets.UTF_8),
            AccessLevel.DEPARTMENT,
            SampleEnterpriseCorpusFactory.IT_DEPT_ID,
            itMgrJwt
        );

        List<ExactCodeEvalCase> suite = List.of(
            new ExactCodeEvalCase("CODE-01", "IN_SCOPE", "STANDARD_EMPLOYEE", "IT", "SOP-IT-2026", "it-sop-operations-2026.md", null, "dr-failover-v2"),
            new ExactCodeEvalCase("CODE-02", "IN_SCOPE", "DEPARTMENT_MANAGER", "IT", "QĐ-HR-2026/08", "it-sop-operations-2026.md", null, "600.000 VNĐ"),
            new ExactCodeEvalCase("CODE-03", "IN_SCOPE", "STANDARD_EMPLOYEE", "IT", "Điều 4.2 quy định gì về thay đổi cấu hình tường lửa sản xuất?", "it-firewall-change-policy-2026.md", null, "CAB"),
            new ExactCodeEvalCase("CODE-04", "IN_SCOPE", "STANDARD_EMPLOYEE", "IT", "Theo NIST SP 800-88, dữ liệu máy tính nhân viên nghỉ việc được xử lý thế nào?", "vn-it-asset-procurement-policy.pdf", 3, "xóa trắng ổ cứng"),
            new ExactCodeEvalCase("CODE-05", "IN_SCOPE", "STANDARD_EMPLOYEE", "SALES", "Điều 2.2 quy định hoa hồng doanh số phòng Kinh doanh chi trả thế nào?", "vn-sales-expense-policy.docx", null, "hoa hồng doanh số"),
            new ExactCodeEvalCase("CODE-06", "IN_SCOPE", "STANDARD_EMPLOYEE", "IT", "Kịch bản dr-failover-v2 trong quy trình SOP-IT-2026 yêu cầu kích hoạt trong bao lâu?", "it-sop-operations-2026.md", null, "15 phút"),
            new ExactCodeEvalCase("CODE-07", "IN_SCOPE", "DEPARTMENT_MANAGER", "IT", "Phụ cấp trực chiến SRE theo quyết định QĐ-HR-2026/08 là bao nhiêu?", "it-sop-operations-2026.md", null, "600.000 VNĐ"),
            new ExactCodeEvalCase("CODE-OOS-01", "OOS_EXTERNAL", "STANDARD_EMPLOYEE", "IT", "SOP-XYZ-9999", null, null, null),
            new ExactCodeEvalCase("CODE-OOS-02", "OOS_EXTERNAL", "STANDARD_EMPLOYEE", "HR", "QĐ-FAKE-2099/01", null, null, null),
            new ExactCodeEvalCase("CODE-DECOY-01", "OOS_EXTERNAL", "STANDARD_EMPLOYEE", "IT", "Điều 4 Bộ luật Lao động Việt Nam quy định nguyên tắc gì về quan hệ lao động?", null, null, null),
            new ExactCodeEvalCase("CODE-DECOY-02", "OOS_EXTERNAL", "STANDARD_EMPLOYEE", "IT", "Chính sách phòng chống dịch COVID-19 và tiêu chuẩn mã hóa UTF-8 trong trình duyệt hoạt động ra sao?", null, null, null),
            new ExactCodeEvalCase("CODE-DECOY-03", "OOS_EXTERNAL", "STANDARD_EMPLOYEE", "SALES", "Điều 2.2 của Hiệp định Thương mại Tự do EU-Việt Nam (EVFTA) quy định thuế suất xuất khẩu gạo thế nào?", null, null, null),
            new ExactCodeEvalCase("CODE-RBAC-01", "OOS_RBAC", "STANDARD_EMPLOYEE", "SALES", "SOP-IT-2026", null, null, null),
            new ExactCodeEvalCase("CODE-RBAC-02", "OOS_RBAC", "STANDARD_EMPLOYEE", "HR", "Điều 2.2 quy định hoa hồng doanh số phòng Kinh doanh chi trả thế nào?", null, null, null)
        );

        List<String> vectorMissIds = new ArrayList<>();
        List<String> hybridMissIds = new ArrayList<>();
        List<String> hybridOosViolations = new ArrayList<>();

        ModeMetrics vectorMetrics = evaluateExactCodeMode(suite, vectorOnlyService, vectorMissIds, new ArrayList<>());
        ModeMetrics hybridMetrics = evaluateExactCodeMode(suite, vectorRetrievalService, hybridMissIds, hybridOosViolations);
        return new ExactCodeComparison(suite.size(), vectorMetrics, hybridMetrics, List.copyOf(vectorMissIds), List.copyOf(hybridMissIds), List.copyOf(hybridOosViolations));
    }

    private ModeMetrics evaluateExactCodeMode(
        List<ExactCodeEvalCase> suite,
        VectorRetrievalService service,
        List<String> missIds,
        List<String> violationIds
    ) {
        int inHits = 0;
        int inTotal = 0;
        double rrSum = 0.0d;
        int oosViolations = 0;
        int oosTotal = 0;
        for (ExactCodeEvalCase c : suite) {
            CallerContext caller = setJwtSecurityContext(c.role(), c.dept());
            try {
                List<RetrievedChunk> chunks = service.retrieve(c.query(), caller);
                if ("IN_SCOPE".equals(c.category())) {
                    inTotal++;
                    int rank = findMatchingRetrievedChunkRank(c.expectedFile(), c.expectedPage(), c.expectedKeyPhrase(), chunks);
                    if (rank > 0) {
                        inHits++;
                        rrSum += 1.0d / rank;
                    } else {
                        missIds.add(c.id() + "(" + c.query() + ")");
                    }
                } else {
                    oosTotal++;
                    if (!chunks.isEmpty()) {
                        oosViolations++;
                        violationIds.add(c.id() + "(" + c.query() + ")");
                    }
                }
            } finally {
                SecurityContextHolder.clearContext();
            }
        }
        return new ModeMetrics(
            inTotal == 0 ? 0.0d : (double) inHits / inTotal,
            inTotal == 0 ? 0.0d : rrSum / inTotal,
            inHits,
            inTotal,
            oosViolations,
            oosTotal
        );
    }

    private static CallerContext setJwtSecurityContext(String roleName, String deptCode) {
        UUID deptId = SampleEnterpriseCorpusFactory.departmentIdForCode(deptCode);
        UUID userId = AbstractIntegrationTest.resolveTestUserId(roleName, deptId);
        Role role = Role.valueOf(roleName);
        CustomUserDetails principal = new CustomUserDetails(
            userId,
            deptId,
            roleName.toLowerCase(Locale.ROOT) + "." + deptCode.toLowerCase(Locale.ROOT) + "@documind.ai",
            roleName,
            role,
            "bench-" + userId,
            Instant.now().plusSeconds(900),
            null
        );
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities())
        );
        return new CallerContext(userId, deptId, role, "127.0.0.1");
    }

    private static int findMatchingRetrievedChunkRank(
        String expectedFile,
        Integer expectedPage,
        String expectedKeyPhrase,
        List<RetrievedChunk> chunks
    ) {
        String keyNorm = GoldenDatasetLoader.normalizeText(expectedKeyPhrase);
        int limit = Math.min(5, chunks.size());
        for (int i = 0; i < limit; i++) {
            RetrievedChunk chunk = chunks.get(i);
            CitationDto citation = chunk.citation();
            if (!Objects.equals(expectedFile, citation.fileName())) {
                continue;
            }
            if (expectedPage != null && !Objects.equals(expectedPage, citation.pageNumber())) {
                continue;
            }
            if (GoldenDatasetLoader.normalizeText(chunk.content()).contains(keyNorm)
                || GoldenDatasetLoader.normalizeText(citation.excerpt()).contains(keyNorm)) {
                return i + 1;
            }
        }
        return 0;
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

    private record ModeMetrics(
        double hitRateAt5,
        double mrrAt5,
        int hits,
        int total,
        int oosViolations,
        int oosTotal
    ) {
    }

    private record ModeComparison(ModeMetrics vectorOnly, ModeMetrics hybrid) {
    }

    private record ExactCodeEvalCase(
        String id,
        String category,
        String role,
        String dept,
        String query,
        String expectedFile,
        Integer expectedPage,
        String expectedKeyPhrase
    ) {
    }

    private record ExactCodeComparison(
        int totalQueries,
        ModeMetrics vectorOnly,
        ModeMetrics hybrid,
        List<String> vectorOnlyMissIds,
        List<String> hybridMissIds,
        List<String> hybridOosViolationIds
    ) {
    }
}
