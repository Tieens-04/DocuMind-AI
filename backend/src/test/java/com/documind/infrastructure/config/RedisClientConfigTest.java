package com.documind.infrastructure.config;

import io.lettuce.core.ClientOptions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class RedisClientConfigTest {

    @Test
    void configuresTcpKeepAliveConnectTimeoutAndCommandTimeoutOptions() {
        RedisClientConfig config = new RedisClientConfig();

        LettuceClientConfigurationBuilderCustomizer customizer =
            config.lettuceClientKeepAliveCustomizer(Duration.ofMillis(1200));
        LettuceClientConfiguration.LettuceClientConfigurationBuilder builder =
            LettuceClientConfiguration.builder();
        customizer.customize(builder);
        LettuceClientConfiguration clientConfig = builder.build();

        ClientOptions options = clientConfig.getClientOptions().orElseThrow();
        assertThat(options.getSocketOptions().isKeepAlive()).isTrue();
        assertThat(options.getSocketOptions().getConnectTimeout()).isEqualTo(Duration.ofMillis(1200));
        assertThat(options.getTimeoutOptions().isTimeoutCommands()).isTrue();

        LettuceClientConfigurationBuilderCustomizer fallbackCustomizer =
            config.lettuceClientKeepAliveCustomizer(Duration.ZERO);
        LettuceClientConfiguration.LettuceClientConfigurationBuilder fallbackBuilder =
            LettuceClientConfiguration.builder();
        fallbackCustomizer.customize(fallbackBuilder);
        assertThat(fallbackBuilder.build().getClientOptions().orElseThrow().getSocketOptions().getConnectTimeout())
            .isEqualTo(Duration.ofSeconds(1));

        LettuceClientConfigurationBuilderCustomizer nullCustomizer =
            config.lettuceClientKeepAliveCustomizer(null);
        LettuceClientConfiguration.LettuceClientConfigurationBuilder nullBuilder =
            LettuceClientConfiguration.builder();
        nullCustomizer.customize(nullBuilder);
        assertThat(nullBuilder.build().getClientOptions().orElseThrow().getSocketOptions().getConnectTimeout())
            .isEqualTo(Duration.ofSeconds(1));
    }
}
