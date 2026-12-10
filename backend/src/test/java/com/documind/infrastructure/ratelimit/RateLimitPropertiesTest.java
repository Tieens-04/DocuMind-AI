package com.documind.infrastructure.ratelimit;

import com.documind.domain.enums.Role;
import com.documind.exception.DocumentAccessDeniedException;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RateLimitPropertiesTest {

    @Test
    void defaultsMatchCanonicalQuotasAndResolvePerRoleAndOperation() {
        RateLimitProperties defaults = RateLimitProperties.defaults();
        assertThat(defaults.enabled()).isTrue();
        assertThat(defaults.expirationBuffer()).isEqualTo(Duration.ofSeconds(10));
        assertThat(defaults.periodFor(RateLimitOperation.CHAT)).isEqualTo(Duration.ofMinutes(1));
        assertThat(defaults.periodFor(RateLimitOperation.UPLOAD)).isEqualTo(Duration.ofMinutes(1));

        assertThat(defaults.limitFor(RateLimitOperation.CHAT, Role.STANDARD_EMPLOYEE)).isEqualTo(15);
        assertThat(defaults.limitFor(RateLimitOperation.CHAT, Role.DEPARTMENT_MANAGER)).isEqualTo(30);
        assertThat(defaults.limitFor(RateLimitOperation.CHAT, Role.SYSTEM_ADMIN)).isEqualTo(60);

        assertThat(defaults.limitFor(RateLimitOperation.UPLOAD, Role.DEPARTMENT_MANAGER)).isEqualTo(5);
        assertThat(defaults.limitFor(RateLimitOperation.UPLOAD, Role.SYSTEM_ADMIN)).isEqualTo(10);
        assertThat(defaults.login().period()).isEqualTo(Duration.ofMinutes(1));
        assertThat(defaults.login().ipEmailLimit()).isEqualTo(10);
        assertThat(defaults.login().ipLimit()).isEqualTo(60);
        assertThat(defaults.refresh().period()).isEqualTo(Duration.ofMinutes(1));
        assertThat(defaults.refresh().ipLimit()).isEqualTo(60);
        assertThatThrownBy(() -> defaults.limitFor(RateLimitOperation.UPLOAD, Role.STANDARD_EMPLOYEE))
            .isInstanceOf(DocumentAccessDeniedException.class);
    }

    @Test
    void rejectsOutOfRangePeriodsBuffersAndLimits() {
        assertThatThrownBy(() -> new RateLimitProperties(
            true,
            Duration.ofSeconds(-1),
            RateLimitProperties.ChatLimits.defaults(),
            RateLimitProperties.UploadLimits.defaults()
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new RateLimitProperties.ChatLimits(Duration.ofMillis(50), 15, 30, 60))
            .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new RateLimitProperties.ChatLimits(Duration.ofMinutes(1), 0, 30, 60))
            .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new RateLimitProperties.UploadLimits(Duration.ofMinutes(1), 5, 100_001))
            .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new RateLimitProperties.LoginLimits(Duration.ofMinutes(1), 0, 60))
            .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new RateLimitProperties.RefreshLimits(Duration.ofMillis(50), 60))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RateLimitProperties.RefreshLimits(Duration.ofDays(2), 60))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RateLimitProperties.RefreshLimits(Duration.ofMinutes(1), 0))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RateLimitProperties.RefreshLimits(Duration.ofMinutes(1), 100_001))
            .isInstanceOf(IllegalArgumentException.class);

        RateLimitProperties withNulls5 = new RateLimitProperties(true, null, null, null, null);
        assertThat(withNulls5.refresh()).isEqualTo(RateLimitProperties.RefreshLimits.defaults());

        RateLimitProperties withNulls = new RateLimitProperties(true, null, null, null, null, null);
        assertThat(withNulls.expirationBuffer()).isEqualTo(Duration.ofSeconds(10));
        assertThat(withNulls.chat()).isEqualTo(RateLimitProperties.ChatLimits.defaults());
        assertThat(withNulls.upload()).isEqualTo(RateLimitProperties.UploadLimits.defaults());
        assertThat(withNulls.login()).isEqualTo(RateLimitProperties.LoginLimits.defaults());
        assertThat(withNulls.refresh()).isEqualTo(RateLimitProperties.RefreshLimits.defaults());

        assertThat(new RateLimitProperties.ChatLimits(null, 1, 2, 3).period()).isEqualTo(Duration.ofMinutes(1));
        assertThat(new RateLimitProperties.UploadLimits(null, 1, 2).period()).isEqualTo(Duration.ofMinutes(1));
        assertThat(new RateLimitProperties.LoginLimits(null, 1, 2).period()).isEqualTo(Duration.ofMinutes(1));
        assertThat(new RateLimitProperties.RefreshLimits(null, 5).period()).isEqualTo(Duration.ofMinutes(1));

        assertThatThrownBy(() -> new RateLimitProperties(true, Duration.ofHours(2), null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RateLimitProperties.ChatLimits(Duration.ofDays(2), 15, 30, 60))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
