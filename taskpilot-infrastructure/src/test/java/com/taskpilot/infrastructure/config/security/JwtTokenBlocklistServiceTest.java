package com.taskpilot.infrastructure.config.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JwtTokenBlocklistServiceTest {

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private JwtTokenBlocklistService service(String provider) {
        ObjectProvider<StringRedisTemplate> templates = mock(ObjectProvider.class);
        when(templates.getIfAvailable()).thenReturn(redis);
        when(redis.opsForValue()).thenReturn(values);
        JwtTokenBlocklistService service = new JwtTokenBlocklistService(templates);
        ReflectionTestUtils.setField(service, "provider", provider);
        return service;
    }

    @Test
    void memory_findsOnlyRevokedTokens() {
        JwtTokenBlocklistService service = service("memory");
        service.revoke("revoked", Instant.now().plusSeconds(60));

        assertThat(service.findRevoked(Arrays.asList("revoked", "valid", " ", null))).containsExactly("revoked");
        assertThat(service.findRevoked(List.of())).isEmpty();
    }

    @Test
    void redis_asksOnceForAllTokens() {
        JwtTokenBlocklistService service = service("redis");
        when(values.multiGet(anyCollection())).thenReturn(Arrays.asList(null, "1", null));

        assertThat(service.findRevoked(List.of("a", "b", "c"))).isEqualTo(Set.of("b"));
        verify(redis, never()).hasKey(anyString());
    }

    @Test
    void redis_withoutAnAnswerForEveryTokenFailsClosed() {
        JwtTokenBlocklistService service = service("redis");
        when(values.multiGet(anyCollection())).thenReturn(null);

        assertThatThrownBy(() -> service.findRevoked(List.of("a"))).isInstanceOf(IllegalStateException.class);
    }
}
