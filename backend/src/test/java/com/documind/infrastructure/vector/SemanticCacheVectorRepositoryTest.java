package com.documind.infrastructure.vector;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SemanticCacheVectorRepositoryTest {

    @AfterEach
    void cleanUpTxSync() {
        TransactionSynchronizationManager.clear();
    }

    @Test
    void validatesSaveFindExplainArgumentsAndHandlesNullOptionalInputs() throws JsonProcessingException {
        JdbcClient jdbcClient = mock(JdbcClient.class);
        ObjectMapper mapper = mock(ObjectMapper.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> jdbcProvider = mock(ObjectProvider.class);
        when(jdbcProvider.getObject()).thenReturn(jdbcClient);
        SemanticCacheVectorRepository repo = new SemanticCacheVectorRepository(jdbcProvider, null, mapper);

        float[] validVec = unitVec1024();
        assertThatThrownBy(() -> repo.save(null, 1L, "h", "q", validVec, "a", List.of(), "groq", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.save("   ", 1L, "h", "q", validVec, "a", List.of(), "groq", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.save("PUBLIC", 0L, "h", "q", validVec, "a", List.of(), "groq", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.save("PUBLIC", 1L, null, "q", validVec, "a", List.of(), "groq", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.save("PUBLIC", 1L, "   ", "q", validVec, "a", List.of(), "groq", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.findBestMatchWithoutIncrement("PUBLIC", 1L, validVec, Double.NaN))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.explainCosineSearch("PUBLIC", 1L, validVec, 0))
            .isInstanceOf(IllegalArgumentException.class);

        repo.recordHit(null);

        when(mapper.writeValueAsString(List.of())).thenThrow(new JsonProcessingException("boom") {});
        assertThatThrownBy(() -> repo.save("PUBLIC", 1L, "hash-1", "q", validVec, "ans", null, "groq", null))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void saveAndFindAndExplainWorkWithoutTransactionManagerAndMapResultSetRows() throws SQLException {
        JdbcClient jdbcClient = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class, Mockito.RETURNS_SELF);
        JdbcClient.MappedQuerySpec<UUID> uuidQuery = mock(JdbcClient.MappedQuerySpec.class);
        JdbcClient.MappedQuerySpec<String> strQuery = mock(JdbcClient.MappedQuerySpec.class);
        JdbcClient.MappedQuerySpec<SemanticCacheEntry> entryQuery = mock(JdbcClient.MappedQuerySpec.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

        SemanticCacheVectorRepository repo = new SemanticCacheVectorRepository(jdbcClient, mapper);

        UUID expectedId = UUID.randomUUID();
        when(jdbcClient.sql(anyString())).thenReturn(spec);
        when(spec.query(UUID.class)).thenReturn(uuidQuery);
        when(uuidQuery.single()).thenReturn(expectedId);

        UUID saved = repo.save("PUBLIC", 1L, "hash", "q", unitVec1024(), "ans", null, "groq", null);
        assertThat(saved).isEqualTo(expectedId);
        verify(spec).param(eq("citations"), eq("[]"));
        verify(spec).param(eq("expiresAt"), eq(null), eq(Types.TIMESTAMP_WITH_TIMEZONE));

        when(spec.query(String.class)).thenReturn(strQuery);
        when(strQuery.list()).thenReturn(List.of("Index Scan"));
        assertThat(repo.explainCosineSearch("PUBLIC", 1L, unitVec1024(), 3)).containsExactly("Index Scan");

        // Capture RowMapper for queryBestMatch and test blank vs corrupt citations_json
        when(spec.query(any(RowMapper.class))).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            RowMapper<SemanticCacheEntry> rm = inv.getArgument(0);
            ResultSet rs = mock(ResultSet.class);
            OffsetDateTime exp = OffsetDateTime.now(ZoneOffset.UTC).plusHours(1);
            when(rs.getObject("id", UUID.class)).thenReturn(expectedId);
            when(rs.getString("rbac_scope")).thenReturn("PUBLIC");
            when(rs.getLong("scope_version")).thenReturn(1L);
            when(rs.getString("query_hash")).thenReturn("hash");
            when(rs.getString("query_text")).thenReturn("q");
            when(rs.getString("response_content")).thenReturn("ans");
            when(rs.getString("model_provider")).thenReturn("groq");
            when(rs.getDouble("similarity_score")).thenReturn(0.97d);
            when(rs.getObject("expires_at", OffsetDateTime.class)).thenReturn(exp);

            when(rs.getString("citations_json")).thenReturn("   ");
            SemanticCacheEntry blankMapped = rm.mapRow(rs, 0);
            assertThat(blankMapped.citations()).isEmpty();

            when(rs.getString("citations_json")).thenReturn(null);
            assertThat(rm.mapRow(rs, 0).citations()).isEmpty();

            when(rs.getString("citations_json")).thenReturn("[{bad-json");
            assertThatThrownBy(() -> rm.mapRow(rs, 0)).isInstanceOf(IllegalStateException.class);
            return entryQuery;
        });
        when(entryQuery.optional()).thenReturn(Optional.empty());
        assertThat(repo.findBestMatchWithoutIncrement("PUBLIC", 1L, unitVec1024(), 0.9d)).isEmpty();
    }

    private static float[] unitVec1024() {
        float[] vec = new float[1024];
        vec[0] = 1.0f;
        return vec;
    }

    @Test
    void handlesReadOnlyTransactionAsyncFlushFailuresAndShutdownDrain() {
        JdbcClient jdbcClient = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class, Mockito.RETURNS_SELF);
        when(jdbcClient.sql(anyString())).thenReturn(spec);

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class)))
            .thenAnswer(inv -> new SimpleTransactionStatus());

        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> jdbcProvider = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<PlatformTransactionManager> txProvider = mock(ObjectProvider.class);
        when(jdbcProvider.getObject()).thenReturn(jdbcClient);
        when(txProvider.getIfAvailable()).thenReturn(txManager);

        SemanticCacheVectorRepository repo = new SemanticCacheVectorRepository(
            jdbcProvider,
            txProvider,
            new ObjectMapper().findAndRegisterModules()
        );

        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        when(spec.update()).thenThrow(new RuntimeException("transient DB lock")).thenReturn(1);

        UUID cachedEntryId = UUID.randomUUID();
        repo.recordHit(cachedEntryId);
        repo.flushOnShutdown();

        verify(txManager).rollback(any(TransactionStatus.class));
        verify(txManager).commit(any(TransactionStatus.class));
        verify(spec, times(2)).update();

        // Direct synchronous increment when no PlatformTransactionManager is configured
        TransactionSynchronizationManager.clear();
        JdbcClient noTxJdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec noTxSpec = mock(JdbcClient.StatementSpec.class, Mockito.RETURNS_SELF);
        when(noTxJdbc.sql(anyString())).thenReturn(noTxSpec);
        when(noTxSpec.update()).thenReturn(1);

        SemanticCacheVectorRepository noTxRepo = new SemanticCacheVectorRepository(
            noTxJdbc,
            new ObjectMapper().findAndRegisterModules()
        );
        UUID directEntryId = UUID.randomUUID();
        noTxRepo.recordHit(directEntryId);
        verify(noTxSpec, times(1)).update();
        verify(noTxSpec).param("id", directEntryId);
        verify(noTxSpec).param("delta", 1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void validatesPgVectorLiteralsSemanticCacheEntryAndDocumentChunkVectorRepositoryBranches() {
        assertThatThrownBy(() -> PgVectorLiterals.toNonZeroFiniteVectorLiteral(null, null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("vector");
        assertThatThrownBy(() -> PgVectorLiterals.toNonZeroFiniteVectorLiteral(new float[0], "   "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("vector");
        assertThatThrownBy(() -> PgVectorLiterals.toNonZeroFiniteVectorLiteral(new float[3], "queryVector"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("1024");

        float[] nanVec = unitVec1024();
        nanVec[5] = Float.NaN;
        assertThatThrownBy(() -> PgVectorLiterals.toNonZeroFiniteVectorLiteral(nanVec, "queryVector"))
            .isInstanceOf(IllegalArgumentException.class);

        float[] infVec = unitVec1024();
        infVec[5] = Float.POSITIVE_INFINITY;
        assertThatThrownBy(() -> PgVectorLiterals.toNonZeroFiniteVectorLiteral(infVec, "queryVector"))
            .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> PgVectorLiterals.toNonZeroFiniteVectorLiteral(new float[1024], "queryVector"))
            .isInstanceOf(IllegalArgumentException.class);

        SemanticCacheEntry entryWithNullCitations = new SemanticCacheEntry(
            UUID.randomUUID(), "PUBLIC", 1L, "h", "q", "a", null, "groq", 0.95d, null
        );
        assertThat(entryWithNullCitations.citations()).isEmpty();

        JdbcClient jdbcClient = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class, Mockito.RETURNS_SELF);
        JdbcClient.MappedQuerySpec<Long> longQuery = mock(JdbcClient.MappedQuerySpec.class);
        JdbcClient.MappedQuerySpec<String> strQuery = mock(JdbcClient.MappedQuerySpec.class);
        when(jdbcClient.sql(anyString())).thenReturn(spec);
        when(spec.query(Long.class)).thenReturn(longQuery);
        when(spec.query(String.class)).thenReturn(strQuery);
        when(longQuery.single()).thenReturn(null, 4L);
        when(spec.update()).thenReturn(2);
        when(strQuery.list()).thenReturn(List.of("Index Scan"));

        ObjectProvider<JdbcClient> jdbcProvider = mock(ObjectProvider.class);
        when(jdbcProvider.getObject()).thenReturn(jdbcClient);
        DocumentChunkVectorRepository chunkRepo = new DocumentChunkVectorRepository(jdbcProvider);

        UUID docId = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        assertThat(chunkRepo.countByDocumentId(docId)).isZero();
        assertThat(chunkRepo.countByDocumentId(docId)).isEqualTo(4L);

        assertThatThrownBy(() -> chunkRepo.deleteByDocumentIdAndVersionLessThan(docId, 0))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(chunkRepo.deleteByDocumentIdAndVersionLessThan(docId, 2)).isEqualTo(2);

        assertThatThrownBy(() -> chunkRepo.deleteByDocumentIdAndVersion(docId, 0))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(chunkRepo.deleteByDocumentIdAndVersion(docId, 1)).isEqualTo(2);

        assertThatThrownBy(() -> chunkRepo.deleteByDocumentIdAndVersionFromIndex(docId, 0, 0))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> chunkRepo.deleteByDocumentIdAndVersionFromIndex(docId, 1, -1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(chunkRepo.deleteByDocumentIdAndVersionFromIndex(docId, 1, 0)).isEqualTo(2);

        assertThatThrownBy(() -> chunkRepo.explainCosineSearch(unitVec1024(), 0))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(chunkRepo.explainCosineSearch(unitVec1024(), 5)).containsExactly("Index Scan");

        assertThatThrownBy(() -> chunkRepo.explainFilteredCosineSearch(deptId, unitVec1024(), 0))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(chunkRepo.explainFilteredCosineSearch(deptId, unitVec1024(), 5)).containsExactly("Index Scan");

        // Verify transaction-scoped hnsw.ef_search clamping and SET LOCAL SQL emission
        JdbcClient efJdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec efSpec = mock(JdbcClient.StatementSpec.class, Mockito.RETURNS_SELF);
        JdbcClient.MappedQuerySpec<SemanticCacheEntry> efQuery = mock(JdbcClient.MappedQuerySpec.class);
        when(efJdbc.sql(anyString())).thenReturn(efSpec);
        when(efSpec.query(any(RowMapper.class))).thenReturn(efQuery);
        when(efQuery.optional()).thenReturn(Optional.empty());
        PlatformTransactionManager efTx = mock(PlatformTransactionManager.class);
        when(efTx.getTransaction(any(TransactionDefinition.class))).thenAnswer(inv -> new SimpleTransactionStatus());
        ObjectProvider<JdbcClient> efJdbcProvider = mock(ObjectProvider.class);
        ObjectProvider<PlatformTransactionManager> efTxProvider = mock(ObjectProvider.class);
        when(efJdbcProvider.getObject()).thenReturn(efJdbc);
        when(efTxProvider.getIfAvailable()).thenReturn(efTx);

        SemanticCacheVectorRepository tunedRepo = new SemanticCacheVectorRepository(
            efJdbcProvider, efTxProvider, new ObjectMapper().findAndRegisterModules(), 32
        );
        assertThat(tunedRepo.findBestMatchWithoutIncrement("PUBLIC", 1L, unitVec1024(), 0.94d)).isEmpty();
        verify(efJdbc).sql("SET LOCAL hnsw.iterative_scan = 'relaxed_order'; SET LOCAL hnsw.ef_search = 32");
    }
}
