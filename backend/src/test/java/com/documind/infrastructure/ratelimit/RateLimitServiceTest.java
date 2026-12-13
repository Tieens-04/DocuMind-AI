package com.documind.infrastructure.ratelimit;

import com.documind.domain.enums.Role;
import com.documind.exception.RateLimitStoreUnavailableException;
import com.documind.service.document.CallerContext;
import io.github.bucket4j.BucketConfiguration;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.VerboseBucket;
import io.github.bucket4j.VerboseResult;
import io.github.bucket4j.distributed.BucketProxy;
import io.github.bucket4j.distributed.proxy.RemoteBucketBuilder;
import io.github.bucket4j.redis.lettuce.cas.LettuceBasedProxyManager;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.codec.RedisCodec;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RateLimitServiceTest {

    private static final RedisURI TEST_URI = RedisURI.builder()
        .withHost("localhost")
        .withPort(6380)
        .withTimeout(Duration.ofMillis(300))
        .build();

    private static final CallerContext CALLER = new CallerContext(
        UUID.randomUUID(),
        UUID.randomUUID(),
        Role.STANDARD_EMPLOYEE,
        "127.0.0.1"
    );

    @Test
    @SuppressWarnings("unchecked")
    void preservesOpenMultiplexedConnectionPreventsAbaEvictionAndBlocksReopenAfterClose() {
        RedisClient redisClient = mock(RedisClient.class);
        StatefulRedisConnection<String, byte[]> conn1 = mock(StatefulRedisConnection.class);
        StatefulRedisConnection<String, byte[]> conn2 = mock(StatefulRedisConnection.class);
        when(conn1.async()).thenReturn(mock(RedisAsyncCommands.class));
        when(conn2.async()).thenReturn(mock(RedisAsyncCommands.class));
        AtomicBoolean conn1Open = new AtomicBoolean(true);
        AtomicBoolean conn2Open = new AtomicBoolean(true);
        when(conn1.isOpen()).thenAnswer(inv -> conn1Open.get());
        when(conn2.isOpen()).thenAnswer(inv -> conn2Open.get());
        when(redisClient.connect(any(RedisCodec.class), any(RedisURI.class)))
            .thenReturn(conn1, conn2);

        RateLimitService service = new RateLimitService(
            redisClient,
            TEST_URI,
            () -> null,
            RateLimitProperties.defaults(),
            Duration.ofMillis(500)
        );

        RateLimitService.ActiveLimiterState state1 = service.ensureState();
        // Transient timeout on an open multiplexed connection must NOT tear it down
        service.evictBrokenConnectionIfSame(state1);
        verify(conn1, never()).close();
        assertThat(service.ensureState()).isSameAs(state1);

        // Simulate conn1 actually dropping -> another thread opens state2 -> delayed ABA eviction of state1 must NOT close state2
        conn1Open.set(false);
        RateLimitService.ActiveLimiterState state2 = service.ensureState();
        assertThat(state2).isNotSameAs(state1);
        verify(conn1, times(1)).close();

        service.evictBrokenConnectionIfSame(state1);
        verify(conn2, never()).close();
        assertThat(service.ensureState()).isSameAs(state2);

        // After @PreDestroy close(), service must never reopen a leaked connection
        service.close();
        verify(conn2, times(1)).close();
        assertThatThrownBy(() -> service.consume(RateLimitOperation.CHAT, CALLER, CALLER.departmentId(), "/api/v1/chat/ask"))
            .isInstanceOf(RateLimitStoreUnavailableException.class);
        verify(redisClient, times(2)).connect(any(RedisCodec.class), any(RedisURI.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void connectFailureArmsShortBackoffSoConcurrentCallersFailFastWithoutLockConvoy() {
        RedisClient redisClient = mock(RedisClient.class);
        when(redisClient.connect(any(RedisCodec.class), any(RedisURI.class)))
            .thenThrow(new RedisConnectionException("Connection refused"));

        try (RateLimitService service = new RateLimitService(
            redisClient,
            TEST_URI,
            () -> null,
            RateLimitProperties.defaults(),
            Duration.ofSeconds(5)
        )) {
            assertThatThrownBy(() -> service.consume(RateLimitOperation.CHAT, CALLER, CALLER.departmentId(), "/api/v1/chat/ask"))
                .isInstanceOf(RateLimitStoreUnavailableException.class);
            assertThatThrownBy(() -> service.consume(RateLimitOperation.CHAT, CALLER, CALLER.departmentId(), "/api/v1/chat/ask"))
                .isInstanceOf(RateLimitStoreUnavailableException.class);
            assertThatThrownBy(() -> service.consume(RateLimitOperation.CHAT, CALLER, CALLER.departmentId(), "/api/v1/chat/ask"))
                .isInstanceOf(RateLimitStoreUnavailableException.class);

            verify(redisClient, times(1)).connect(any(RedisCodec.class), any(RedisURI.class));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void coversDisabledGuardsAnonymousKeyFactoryUriOptionsAndFallbackClientCleanup() throws Exception {
        RedisClient disabledRedisClient = mock(RedisClient.class);
        try (RateLimitService disabled = new RateLimitService(
            disabledRedisClient, TEST_URI, () -> null,
            new RateLimitProperties(false, Duration.ofSeconds(10), RateLimitProperties.ChatLimits.defaults(), RateLimitProperties.UploadLimits.defaults()),
            Duration.ofMillis(100)
        )) {
            disabled.consume(RateLimitOperation.CHAT, CALLER, null, "/api/v1/chat/ask");
            disabled.consumeLoginAttempt("127.0.0.1", "a@b.com", "/api/v1/auth/login");
            disabled.consumeRefreshAttempt("127.0.0.1", "/api/v1/auth/refresh");

            assertThatThrownBy(() -> disabled.consume(RateLimitOperation.CHAT, null, null, "/api/v1/chat/ask"))
                .isInstanceOf(com.documind.exception.AuthenticationRequiredException.class);
            CallerContext nullRoleCaller = new CallerContext(UUID.randomUUID(), null, null, "127.0.0.1");
            assertThatThrownBy(() -> disabled.consume(RateLimitOperation.CHAT, nullRoleCaller, null, "/api/v1/chat/ask"))
                .isInstanceOf(com.documind.exception.AuthenticationRequiredException.class);
        }
        verifyNoInteractions(disabledRedisClient);

        CallerContext anonWithDept = new CallerContext(null, UUID.randomUUID(), Role.STANDARD_EMPLOYEE, "127.0.0.1");
        CallerContext anonNoDept = new CallerContext(null, null, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        assertThat(RateLimitService.buildBucketKey(RateLimitOperation.CHAT, anonWithDept))
            .contains(":anon:" + anonWithDept.departmentId() + ":STANDARD_EMPLOYEE");
        assertThat(RateLimitService.buildBucketKey(RateLimitOperation.CHAT, anonNoDept))
            .contains(":anon:none:STANDARD_EMPLOYEE");

        assertThat(RateLimitService.buildLoginIpEmailBucketKey(null, null))
            .isEqualTo(RateLimitService.buildLoginIpEmailBucketKey("  ", " "));
        assertThat(RateLimitService.buildLoginIpBucketKey(null))
            .isEqualTo(RateLimitService.buildLoginIpBucketKey("   "));
        assertThat(RateLimitService.buildRefreshIpBucketKey(null))
            .startsWith(RateLimitService.KEY_PREFIX + "refresh:ip:")
            .isEqualTo(RateLimitService.buildRefreshIpBucketKey("   "));

        // 1. Missing LettuceConnectionFactory -> RateLimitStoreUnavailableException
        org.springframework.beans.factory.ObjectProvider<org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory> emptyFactoryProvider =
            mock(org.springframework.beans.factory.ObjectProvider.class);
        try (RateLimitService missingFactory = new RateLimitService(emptyFactoryProvider, null, RateLimitProperties.defaults())) {
            assertThatThrownBy(missingFactory::ensureState)
                .isInstanceOf(RateLimitStoreUnavailableException.class);
        }

        // 2. Unsupported native client -> RateLimitStoreUnavailableException
        org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory factory =
            mock(org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory.class);
        org.springframework.data.redis.connection.RedisStandaloneConfiguration standalone =
            mock(org.springframework.data.redis.connection.RedisStandaloneConfiguration.class);
        when(standalone.getHostName()).thenReturn(" ");
        when(standalone.getPort()).thenReturn(0);
        when(standalone.getDatabase()).thenReturn(0);
        when(standalone.getUsername()).thenReturn("admin");
        when(standalone.getPassword()).thenReturn(org.springframework.data.redis.connection.RedisPassword.of("secret"));
        org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration clientCfg =
            org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(250))
                .useSsl().disablePeerVerification().and().build();
        when(factory.getStandaloneConfiguration()).thenReturn(standalone);
        when(factory.getClientConfiguration()).thenReturn(clientCfg);
        when(factory.getNativeClient()).thenReturn(mock(io.lettuce.core.AbstractRedisClient.class));
        org.springframework.beans.factory.ObjectProvider<org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory> factoryProvider =
            mock(org.springframework.beans.factory.ObjectProvider.class);
        when(factoryProvider.getIfAvailable()).thenReturn(factory);

        try (RateLimitService unsupportedClient = new RateLimitService(factoryProvider, null, RateLimitProperties.defaults())) {
            assertThatThrownBy(unsupportedClient::ensureState)
                .isInstanceOf(RateLimitStoreUnavailableException.class);
        }

        // 3. Valid RedisClient via LettuceConnectionFactory + password-only + null clientConfiguration branch
        when(standalone.getUsername()).thenReturn(null);
        when(factory.getClientConfiguration()).thenReturn(null);
        RedisClient nativeRedisClient = mock(RedisClient.class);
        StatefulRedisConnection<String, byte[]> conn = mock(StatefulRedisConnection.class);
        when(conn.async()).thenReturn(mock(RedisAsyncCommands.class));
        when(conn.isOpen()).thenReturn(true);
        when(nativeRedisClient.connect(any(RedisCodec.class), any(RedisURI.class))).thenReturn(conn);
        when(factory.getNativeClient()).thenReturn(nativeRedisClient);

        try (RateLimitService factoryBacked = new RateLimitService(factoryProvider, null, RateLimitProperties.defaults())) {
            assertThat(factoryBacked.ensureState()).isNotNull();
        }

        // 4. Null nativeClient triggers ownedFallbackClient creation on an ephemeral closed port and close() cleanup
        int closedPort;
        try (java.net.ServerSocket ephemeralSocket = new java.net.ServerSocket(0)) {
            closedPort = ephemeralSocket.getLocalPort();
        }
        when(standalone.getHostName()).thenReturn("127.0.0.1");
        when(standalone.getPort()).thenReturn(closedPort);
        when(factory.getNativeClient()).thenReturn(null);
        when(factory.getClientConfiguration()).thenReturn(
            org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(50))
                .build()
        );
        try (RateLimitService fallbackService = new RateLimitService(factoryProvider, null, RateLimitProperties.defaults())) {
            assertThatThrownBy(fallbackService::ensureState)
                .isInstanceOf(io.lettuce.core.RedisException.class);
        }
    }

    @Test
    void failsFastWhenStripeLockTimesOutOrCallerThreadIsInterrupted() throws Exception {
        RedisURI boundedUri = RedisURI.builder()
            .withHost("localhost")
            .withPort(6380)
            .withTimeout(Duration.ofMillis(120))
            .build();
        RedisClient redisClient = mock(RedisClient.class);

        try (RateLimitService service = new RateLimitService(
            redisClient,
            boundedUri,
            () -> null,
            RateLimitProperties.defaults(),
            Duration.ofMillis(500)
        )) {
            String key = RateLimitService.buildBucketKey(RateLimitOperation.CHAT, CALLER);
            ReentrantLock stripeLock = service.lockForKey(key);
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Thread holder = Thread.ofVirtual().start(() -> {
                stripeLock.lock();
                try {
                    held.countDown();
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    stripeLock.unlock();
                }
            });

            try {
                assertThat(held.await(2, TimeUnit.SECONDS)).isTrue();

                long startedNanos = System.nanoTime();
                assertThatThrownBy(() -> service.consume(
                    RateLimitOperation.CHAT, CALLER, CALLER.departmentId(), "/api/v1/chat/stream"
                ))
                    .isInstanceOf(RateLimitStoreUnavailableException.class);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
                assertThat(elapsedMs).isGreaterThanOrEqualTo(80L).isLessThan(2000L);

                AtomicBoolean interruptedAfterCatch = new AtomicBoolean(false);
                AtomicReference<Throwable> thrown = new AtomicReference<>();
                CountDownLatch workerDone = new CountDownLatch(1);
                Thread waiter = Thread.ofVirtual().start(() -> {
                    Thread.currentThread().interrupt();
                    try {
                        service.consume(RateLimitOperation.CHAT, CALLER, CALLER.departmentId(), "/api/v1/chat/stream");
                    } catch (Throwable ex) {
                        thrown.set(ex);
                        interruptedAfterCatch.set(Thread.currentThread().isInterrupted());
                    } finally {
                        Thread.interrupted();
                        workerDone.countDown();
                    }
                });

                assertThat(workerDone.await(2, TimeUnit.SECONDS)).isTrue();
                waiter.join(2000);
                assertThat(thrown.get()).isInstanceOf(RateLimitStoreUnavailableException.class);
                assertThat(interruptedAfterCatch.get()).isTrue();
            } finally {
                release.countDown();
                holder.join(2000);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void serializesConcurrentSameKeyCallsWithinScaledLockWaitBudget() throws Exception {
        RedisURI boundedUri = RedisURI.builder()
            .withHost("localhost")
            .withPort(6380)
            .withTimeout(Duration.ofMillis(250))
            .build();
        RedisClient redisClient = mock(RedisClient.class);
        StatefulRedisConnection<String, byte[]> conn = mock(StatefulRedisConnection.class);
        when(conn.isOpen()).thenReturn(true);

        LettuceBasedProxyManager<String> proxyManager = mock(LettuceBasedProxyManager.class);
        RemoteBucketBuilder<String> bucketBuilder = mock(RemoteBucketBuilder.class);
        BucketProxy bucketProxy = mock(BucketProxy.class);
        VerboseBucket verboseBucket = mock(VerboseBucket.class);
        AtomicReference<BucketConfiguration> requestedConfig = new AtomicReference<>();

        when(proxyManager.builder()).thenReturn(bucketBuilder);
        when(bucketBuilder.build(any(String.class), any(Supplier.class))).thenAnswer(inv -> {
            Supplier<BucketConfiguration> supplier = inv.getArgument(1);
            requestedConfig.set(supplier.get());
            return bucketProxy;
        });
        when(bucketProxy.asVerbose()).thenReturn(verboseBucket);
        when(verboseBucket.tryConsumeAndReturnRemaining(1L)).thenAnswer(inv -> {
            Thread.sleep(100);
            VerboseResult<ConsumptionProbe> result = mock(VerboseResult.class);
            when(result.getValue()).thenReturn(ConsumptionProbe.consumed(14L, 0L));
            when(result.getConfiguration()).thenReturn(requestedConfig.get());
            return result;
        });

        RateLimitService.ActiveLimiterState stubState = new RateLimitService.ActiveLimiterState(conn, proxyManager);
        try (RateLimitService service = new RateLimitService(
            redisClient,
            boundedUri,
            () -> null,
            RateLimitProperties.defaults(),
            Duration.ofMillis(500)
        ) {
            @Override
            ActiveLimiterState ensureState() {
                return stubState;
            }
        }) {
            int threads = 5;
            CyclicBarrier barrier = new CyclicBarrier(threads);
            List<Throwable> errors = new CopyOnWriteArrayList<>();
            List<Thread> workers = new java.util.ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                workers.add(Thread.ofVirtual().start(() -> {
                    try {
                        barrier.await(2, TimeUnit.SECONDS);
                        service.consume(RateLimitOperation.CHAT, CALLER, CALLER.departmentId(), "/api/v1/chat/stream");
                    } catch (Throwable ex) {
                        errors.add(ex);
                    }
                }));
            }
            for (Thread worker : workers) {
                worker.join(5000);
                assertThat(worker.isAlive()).isFalse();
            }
            assertThat(errors).isEmpty();
            assertThat(service.resolveLockTimeout()).isEqualTo(Duration.ofMillis(750));
        }

        assertThat(uriLockTimeout(Duration.ofMillis(120))).isEqualTo(Duration.ofMillis(360));
        assertThat(uriLockTimeout(Duration.ofMillis(1000))).isEqualTo(Duration.ofMillis(3000));
        assertThat(uriLockTimeout(Duration.ofMillis(1500))).isEqualTo(Duration.ofMillis(3000));
        assertThat(uriLockTimeout(Duration.ofMillis(5000))).isEqualTo(Duration.ofMillis(3000));

        org.springframework.beans.factory.ObjectProvider<org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory> factoryProvider =
            mock(org.springframework.beans.factory.ObjectProvider.class);
        org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory factory =
            mock(org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory.class);
        when(factoryProvider.getIfAvailable()).thenReturn(factory);
        when(factory.getClientConfiguration()).thenReturn(
            org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(250))
                .build()
        );
        try (RateLimitService factory250 = new RateLimitService(factoryProvider, null, RateLimitProperties.defaults())) {
            assertThat(factory250.resolveLockTimeout()).isEqualTo(Duration.ofMillis(750));
        }

        when(factory.getClientConfiguration()).thenReturn(null);
        try (RateLimitService factoryDefault = new RateLimitService(factoryProvider, null, RateLimitProperties.defaults())) {
            assertThat(factoryDefault.resolveLockTimeout()).isEqualTo(Duration.ofMillis(3000));
        }
    }

    private static Duration uriLockTimeout(Duration commandTimeout) {
        RedisURI uri = RedisURI.builder()
            .withHost("localhost")
            .withPort(6380)
            .withTimeout(commandTimeout)
            .build();
        try (RateLimitService service = new RateLimitService(
            mock(RedisClient.class),
            uri,
            () -> null,
            RateLimitProperties.defaults(),
            Duration.ofMillis(500)
        )) {
            return service.resolveLockTimeout();
        }
    }
}
