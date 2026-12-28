package com.taskpilot.ai.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class GroqRateLimitCooldownTest {

    @ParameterizedTest(name = "{0} -> {1} ms")
    @CsvSource({
            "5.25s,       6250",
            "21.2925s,    22292",
            "350ms,       1350",
            "2m59.56s,    180560",
            "1h23m45s,    5026000",
            "3d,          86400000"
    })
    @DisplayName("Rests as long as Groq asks, plus one second, and never more than a day")
    void usesTheWaitStatedByGroq(String wait, long expectedMillis) {
        Throwable error = new RuntimeException("429: Rate limit reached for model `openai/gpt-oss-120b` on tokens per minute (TPM): "
                + "Limit 8000, Used 3894, Requested 4806. Please try again in " + wait + ". Need more tokens?");

        assertThat(GroqRateLimitCooldown.from(error)).isEqualTo(Duration.ofMillis(expectedMillis));
    }

    @Test
    @DisplayName("Finds the wait in the cause of a wrapped error")
    void readsTheCause() {
        Throwable error = new IllegalStateException("model failed", new RuntimeException("429: Please try again in 13.89s."));

        assertThat(GroqRateLimitCooldown.from(error)).isEqualTo(Duration.ofMillis(14_890));
    }

    @Test
    @DisplayName("Falls back to ten minutes when Groq gives no wait")
    void fallsBackToTenMinutes() {
        assertThat(GroqRateLimitCooldown.from(new RuntimeException("429: null"))).isEqualTo(Duration.ofMinutes(10));
        assertThat(GroqRateLimitCooldown.from(new RuntimeException((String) null))).isEqualTo(Duration.ofMinutes(10));
    }
}
