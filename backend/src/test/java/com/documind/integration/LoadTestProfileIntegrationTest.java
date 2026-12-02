package com.documind.integration;

import com.documind.domain.enums.AccessLevel;
import com.documind.domain.enums.CacheTier;
import com.documind.domain.enums.Role;
import com.documind.exception.RateLimitExceededException;
import com.documind.exception.RateLimitStoreUnavailableException;
import com.documind.infrastructure.ratelimit.RateLimitOperation;
import com.documind.infrastructure.ratelimit.RateLimitProperties;
import com.documind.infrastructure.ratelimit.RateLimitService;
import com.documind.infrastructure.vector.SemanticCacheVectorRepository;
import com.documind.service.audit.AuditLogService;
import com.documind.service.document.CallerContext;
import com.documind.support.AbstractIntegrationTest;
import com.documind.support.MinioTestcontainersConfig;
import com.documind.support.PostgresTestcontainersConfig;
import com.documind.support.RedisTestcontainersConfig;
import com.documind.support.Week2SseTestClient;
import com.documind.support.Week2SseTestClient.SseFrame;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import software.amazon.awssdk.services.s3.S3Client;
import com.documind.infrastructure.storage.StorageProperties;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the {@code loadtest} profile end-to-end against real PostgreSQL/pgvector, Redis, and MinIO:
 * non-blocking simulated LLM streaming, Bucket4j CAS enabled, HikariCP/HNSW tuning, and {@code ttftMs}
 * telemetry on SSE {@code event: done}.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "DOCUMIND_ENV_FILE=.env.test-isolated",
        "spring.main.allow-bean-definition-overriding=true",
        "documind.ingestion.worker.enabled=true",
        "documind.security.dev-caller-fallback.enabled=false",
        "documind.ai.loadtest.ttft-delay-ms=150",
        "documind.ai.loadtest.stream-duration-ms=210",
        "documind.ai.loadtest.chunk-count=4",
        "documind.ai.loadtest.rewrite-delay-ms=20"
    }
)
@ActiveProfiles({"dev", "loadtest"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import({
    PostgresTestcontainersConfig.ContainerOnly.class,
    RedisTestcontainersConfig.class,
    MinioTestcontainersConfig.class,
    LoadTestProfileIntegrationTest.DeterministicEmbeddingConfig.class
})
class LoadTestProfileIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private S3Client s3Client;

    @Autowired
    private StorageProperties storageProperties;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private SemanticCacheVectorRepository semanticCacheVectorRepository;

    @Autowired
    private RateLimitService rateLimitService;

    @Autowired
    private ObjectProvider<LettuceConnectionFactory> lettuceConnectionFactoryProvider;

    @Autowired(required = false)
    private AuditLogService auditLogService;

    private Week2SseTestClient client;

    @BeforeAll
    void initClient() {
        client = new Week2SseTestClient(objectMapper);
    }

    @AfterAll
    void closeClient() {
        if (client != null) {
            client.close();
        }
    }

    @BeforeEach
    void resetState() throws InterruptedException {
        if (auditLogService != null) {
            auditLogService.awaitPendingWrites(Duration.ofSeconds(5));
        }
        AbstractIntegrationTest.cleanSharedInfrastructure(
            jdbcTemplate,
            stringRedisTemplate,
            s3Client,
            storageProperties.bucket(),
            null,
            Duration.ofSeconds(15)
        );
    }

    @Test
    void loadtestProfileStreamsSimulatedLlmWithTtftTelemetryAndHitsL1CacheOnRepeat() throws Exception {
        assertThat(dataSource).isInstanceOf(HikariDataSource.class);
        assertThat(((HikariDataSource) dataSource).getMaximumPoolSize()).isEqualTo(32);

        float[] queryVec = new float[1024];
        queryVec[0] = 1.0f;
        assertThat(semanticCacheVectorRepository.findBestMatchWithoutIncrement("PUBLIC", 1L, queryVec, 0.94d))
            .isEmpty();

        String hrManagerJwt = client.login(port, Week2SseTestClient.HR_MANAGER_EMAIL, Week2SseTestClient.SEED_DEV_PASSWORD)
            .accessToken();
        String salesEmployeeJwt = client.login(port, Week2SseTestClient.SALES_EMPLOYEE_EMAIL, Week2SseTestClient.SEED_DEV_PASSWORD)
            .accessToken();

        byte[] policyContent = ("Chính sách làm việc kết hợp toàn công ty 2026: "
            + "nhân viên chính thức được làm việc từ xa tối đa 2 ngày mỗi tuần sau thử việc.")
            .getBytes(StandardCharsets.UTF_8);

        client.uploadAndAwaitCompleted(
            port,
            "hybrid-work-loadtest.txt",
            "text/plain",
            policyContent,
            AccessLevel.PUBLIC,
            null,
            hrManagerJwt
        );

        Map<String, Object> askPayload = Map.of("question", "Nhân viên chính thức được làm việc từ xa mấy ngày mỗi tuần?");

        List<SseFrame> uncachedFrames = client.collectAllSseFrames(port, askPayload, salesEmployeeJwt);
        JsonNode uncachedDone = parseDoneFrame(uncachedFrames);
        assertThat(uncachedDone.get("abstained").asBoolean()).isFalse();
        assertThat(uncachedDone.get("cacheHit").asBoolean()).isFalse();
        assertThat(uncachedDone.get("cacheTier").asText()).isEqualTo(CacheTier.NONE.name());
        assertThat(uncachedDone.get("ttftMs").asLong()).isGreaterThanOrEqualTo(120L);
        assertThat(uncachedDone.get("latencyMs").asLong()).isGreaterThanOrEqualTo(uncachedDone.get("ttftMs").asLong());
        assertThat(uncachedDone.path("tokenUsage").get("promptTokens").asInt()).isPositive();

        List<SseFrame> cachedFrames = client.collectAllSseFrames(port, askPayload, salesEmployeeJwt);
        JsonNode cachedDone = parseDoneFrame(cachedFrames);
        assertThat(cachedDone.get("cacheHit").asBoolean()).isTrue();
        assertThat(cachedDone.get("cacheTier").asText()).isEqualTo(CacheTier.L1.name());
        assertThat(cachedDone.get("ttftMs").asLong()).isGreaterThanOrEqualTo(0L);
        assertThat(cachedDone.get("latencyMs").asLong()).isLessThan(1000L);

        // Verify 40 concurrent Virtual Threads hitting the exact same RateLimitService bucket key succeed without CAS timeouts
        CallerContext hotCaller = new CallerContext(
            AbstractIntegrationTest.SALES_EMPLOYEE_USER_ID,
            AbstractIntegrationTest.SALES_DEPT_ID,
            Role.STANDARD_EMPLOYEE,
            "127.0.0.1"
        );
        CountDownLatch ready = new CountDownLatch(40);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService vtExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Void>> futures = IntStream.range(0, 40)
                .mapToObj(i -> vtExecutor.<Void>submit(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    rateLimitService.consume(
                        RateLimitOperation.CHAT,
                        hotCaller,
                        hotCaller.departmentId(),
                        "/api/v1/chat/stream"
                    );
                    return null;
                }))
                .toList();
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Void> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        }

        // Verify exact 30/10 consumption vs 429 split across 40 concurrent VTs on a single key against live Testcontainers Redis
        RateLimitProperties strictProps = new RateLimitProperties(
            true,
            Duration.ofSeconds(10),
            new RateLimitProperties.ChatLimits(Duration.ofMinutes(1), 30, 30, 30),
            RateLimitProperties.UploadLimits.defaults(),
            RateLimitProperties.LoginLimits.defaults()
        );
        CallerContext cappedCaller = new CallerContext(
            UUID.randomUUID(),
            AbstractIntegrationTest.SALES_DEPT_ID,
            Role.STANDARD_EMPLOYEE,
            "127.0.0.1"
        );
        try (RateLimitService cappedLimiter = new RateLimitService(lettuceConnectionFactoryProvider, null, strictProps)) {
            CountDownLatch capReady = new CountDownLatch(40);
            CountDownLatch capStart = new CountDownLatch(1);
            AtomicInteger consumedCount = new AtomicInteger(0);
            AtomicInteger exceededCount = new AtomicInteger(0);
            AtomicInteger unavailableCount = new AtomicInteger(0);
            try (ExecutorService vtExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Void>> futures = IntStream.range(0, 40)
                    .mapToObj(i -> vtExecutor.<Void>submit(() -> {
                        capReady.countDown();
                        assertThat(capStart.await(10, TimeUnit.SECONDS)).isTrue();
                        try {
                            cappedLimiter.consume(
                                RateLimitOperation.CHAT,
                                cappedCaller,
                                cappedCaller.departmentId(),
                                "/api/v1/chat/stream"
                            );
                            consumedCount.incrementAndGet();
                        } catch (RateLimitExceededException ex) {
                            exceededCount.incrementAndGet();
                        } catch (RateLimitStoreUnavailableException ex) {
                            unavailableCount.incrementAndGet();
                        }
                        return null;
                    }))
                    .toList();
                assertThat(capReady.await(10, TimeUnit.SECONDS)).isTrue();
                capStart.countDown();
                for (Future<Void> future : futures) {
                    future.get(15, TimeUnit.SECONDS);
                }
            }
            assertThat(consumedCount.get()).isEqualTo(30);
            assertThat(exceededCount.get()).isEqualTo(10);
            assertThat(unavailableCount.get()).isZero();
        }
    }

    private JsonNode parseDoneFrame(List<SseFrame> frames) throws Exception {
        SseFrame doneFrame = frames.stream()
            .filter(frame -> "done".equals(frame.event()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("Missing SSE done frame in " + frames));
        return objectMapper.readTree(doneFrame.data());
    }

    @TestConfiguration
    static class DeterministicEmbeddingConfig {

        @Bean
        @Primary
        EmbeddingModel deterministicLoadTestEmbeddingModel() {
            return new EmbeddingModel() {
                @Override
                public EmbeddingResponse call(EmbeddingRequest request) {
                    List<Embedding> embeddings = request.getInstructions().stream()
                        .map(text -> new Embedding(unitVector(), 0))
                        .toList();
                    return new EmbeddingResponse(embeddings);
                }

                @Override
                public float[] embed(org.springframework.ai.document.Document document) {
                    return unitVector();
                }

                @Override
                public float[] embed(String text) {
                    return unitVector();
                }

                private static float[] unitVector() {
                    float[] vector = new float[1024];
                    vector[0] = 1.0f;
                    return vector;
                }
            };
        }
    }
}
