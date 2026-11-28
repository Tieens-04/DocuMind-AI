package com.documind.service.maintenance;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StorageHousekeepingSchedulerTest {

    @Test
    @SuppressWarnings("unchecked")
    void executesBoundedBatchDeletesForRefreshTokensAndSemanticCache() {
        JdbcClient jdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec stmt = mock(JdbcClient.StatementSpec.class);
        when(jdbc.sql(anyString())).thenReturn(stmt);
        when(stmt.param(eq("batchSize"), anyInt())).thenReturn(stmt);
        when(stmt.update()).thenReturn(12, 5, 3);

        ObjectProvider<JdbcClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(jdbc);

        StorageHousekeepingScheduler scheduler = new StorageHousekeepingScheduler(provider, 1000);
        StorageHousekeepingScheduler.HousekeepingStats stats = scheduler.runCleanupPass();

        assertThat(stats.deletedRefreshTokens()).isEqualTo(12);
        assertThat(stats.deletedExpiredSemanticCache()).isEqualTo(5);
        assertThat(stats.deletedStaleSemanticCache()).isEqualTo(3);
        assertThat(stats.totalDeleted()).isEqualTo(20);
        verify(stmt, times(3)).param("batchSize", 1000);
        verify(stmt, times(3)).update();
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsZeroCountsWhenJdbcClientUnavailableOrQueryFails() {
        ObjectProvider<JdbcClient> emptyProvider = mock(ObjectProvider.class);
        when(emptyProvider.getIfAvailable()).thenReturn(null);
        StorageHousekeepingScheduler noopScheduler = new StorageHousekeepingScheduler(emptyProvider);
        assertThat(noopScheduler.runCleanupPass().totalDeleted()).isZero();

        JdbcClient failingJdbc = mock(JdbcClient.class);
        when(failingJdbc.sql(anyString())).thenThrow(new IllegalStateException("DB busy"));
        ObjectProvider<JdbcClient> failingProvider = mock(ObjectProvider.class);
        when(failingProvider.getIfAvailable()).thenReturn(failingJdbc);

        StorageHousekeepingScheduler resilientScheduler = new StorageHousekeepingScheduler(failingProvider);
        assertThat(resilientScheduler.runCleanupPass().totalDeleted()).isZero();
    }
}
