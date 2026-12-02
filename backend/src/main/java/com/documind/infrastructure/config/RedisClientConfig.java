package com.documind.infrastructure.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Configures Lettuce socket keepAlive and command timeout options.
 */
@Configuration
public class RedisClientConfig {

    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(1);

    @Bean
    public LettuceClientConfigurationBuilderCustomizer lettuceClientKeepAliveCustomizer(
        @Value("${spring.data.redis.connect-timeout:1s}") Duration connectTimeout
    ) {
        Duration effectiveConnectTimeout = (connectTimeout != null && !connectTimeout.isNegative() && !connectTimeout.isZero())
            ? connectTimeout
            : DEFAULT_CONNECT_TIMEOUT;
        return builder -> builder.clientOptions(
            ClientOptions.builder()
                .socketOptions(SocketOptions.builder()
                    .keepAlive(true)
                    .connectTimeout(effectiveConnectTimeout)
                    .build())
                .timeoutOptions(TimeoutOptions.enabled())
                .build()
        );
    }
}
