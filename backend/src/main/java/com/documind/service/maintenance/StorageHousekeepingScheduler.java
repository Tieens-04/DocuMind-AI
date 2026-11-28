package com.documind.service.maintenance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * Periodically purges expired {@code refresh_tokens} and expired or stale-version
 * {@code semantic_cache} rows in bounded {@code LIMIT 1000} batches so HNSW index quality
 * and PostgreSQL buffer efficiency remain stable under sustained traffic.
 */
@Service
@ConditionalOnProperty(prefix = "documind.housekeeping", name = "enabled", havingValue = "true", matchIfMissing = true)
public class StorageHousekeepingScheduler {

    static final int DEFAULT_BATCH_SIZE = 1000;
    private static final Logger log = LoggerFactory.getLogger(StorageHousekeepingScheduler.class);

    private final ObjectProvider<JdbcClient> jdbcClientProvider;
    private final int batchSize;

    @Autowired
    public StorageHousekeepingScheduler(ObjectProvider<JdbcClient> jdbcClientProvider) {
        this(jdbcClientProvider, DEFAULT_BATCH_SIZE);
    }

    StorageHousekeepingScheduler(ObjectProvider<JdbcClient> jdbcClientProvider, int batchSize) {
        this.jdbcClientProvider = Objects.requireNonNull(jdbcClientProvider, "jdbcClientProvider must not be null");
        this.batchSize = Math.max(1, batchSize);
    }

    @Scheduled(
        initialDelayString = "${documind.housekeeping.initial-delay:PT2M}",
        fixedDelayString = "${documind.housekeeping.interval:PT30M}"
    )
    public HousekeepingStats runCleanupPass() {
        JdbcClient jdbc = jdbcClientProvider.getIfAvailable();
        if (jdbc == null) {
            return new HousekeepingStats(0, 0, 0);
        }
        int deletedRefreshTokens = deleteBatch(jdbc, """
            DELETE FROM refresh_tokens
            WHERE id IN (
                SELECT id
                FROM refresh_tokens
                WHERE expires_at < CURRENT_TIMESTAMP - INTERVAL '1 hour'
                LIMIT :batchSize
            )
            """);

        int deletedExpiredSemanticCache = deleteBatch(jdbc, """
            DELETE FROM semantic_cache
            WHERE id IN (
                SELECT id
                FROM semantic_cache
                WHERE expires_at IS NOT NULL
                  AND expires_at <= CURRENT_TIMESTAMP
                LIMIT :batchSize
            )
            """);

        int deletedStaleSemanticCache = deleteBatch(jdbc, """
            DELETE FROM semantic_cache
            WHERE id IN (
                SELECT sc.id
                FROM semantic_cache sc
                WHERE (
                    sc.rbac_scope = 'ADMIN:GLOBAL'
                    AND sc.scope_version < COALESCE((SELECT SUM(d.cache_version) FROM departments d), 1)
                ) OR (
                    sc.rbac_scope LIKE '%:DEPT:%'
                    AND (
                        NOT EXISTS (
                            SELECT 1
                            FROM departments d
                            WHERE d.id::text = SPLIT_PART(sc.rbac_scope, ':DEPT:', 2)
                        )
                        OR EXISTS (
                            SELECT 1
                            FROM departments d
                            WHERE d.id::text = SPLIT_PART(sc.rbac_scope, ':DEPT:', 2)
                              AND sc.scope_version < d.cache_version
                        )
                    )
                )
                LIMIT :batchSize
            )
            """);

        HousekeepingStats stats = new HousekeepingStats(
            deletedRefreshTokens,
            deletedExpiredSemanticCache,
            deletedStaleSemanticCache
        );
        if (stats.totalDeleted() > 0) {
            log.info(
                "Housekeeping purged expiredRefreshTokens={}, expiredSemanticCache={}, staleVersionSemanticCache={}",
                deletedRefreshTokens,
                deletedExpiredSemanticCache,
                deletedStaleSemanticCache
            );
        }
        return stats;
    }

    private int deleteBatch(JdbcClient jdbc, String sql) {
        try {
            return jdbc.sql(sql)
                .param("batchSize", batchSize)
                .update();
        } catch (RuntimeException ex) {
            log.warn("Housekeeping cleanup query failed safely: {}", ex.getMessage());
            return 0;
        }
    }

    public record HousekeepingStats(
        int deletedRefreshTokens,
        int deletedExpiredSemanticCache,
        int deletedStaleSemanticCache
    ) {
        public int totalDeleted() {
            return deletedRefreshTokens + deletedExpiredSemanticCache + deletedStaleSemanticCache;
        }
    }
}
