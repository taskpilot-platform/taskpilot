package com.taskpilot.infrastructure.config.security.oauth2;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.util.UrlUtils;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OAuth2PublicOriginFilterTest {

    @Test
    void rewritesOAuth2InitiationAndCallbackOriginIgnoringHostileHeadersAndPreservingRemoteAddr() throws Exception {
        OAuth2Properties props = new OAuth2Properties();
        props.setPublicBaseUrl("https://taskpilot952476-taskpilot.hf.space/");
        props.validate();

        OAuth2PublicOriginFilter filter = new OAuth2PublicOriginFilter(props);

        MockHttpServletRequest callbackReq = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        callbackReq.setScheme("http");
        callbackReq.setSecure(false);
        callbackReq.setServerName("internal-container");
        callbackReq.setServerPort(7860);
        callbackReq.setRemoteAddr("10.0.0.42");
        callbackReq.setQueryString("code=abc&state=xyz");
        callbackReq.addHeader("Host", "evil.attacker.invalid:7860");
        callbackReq.addHeader("X-Forwarded-Host", "evil.attacker.invalid");
        callbackReq.addHeader("X-Forwarded-Proto", "http");
        callbackReq.addHeader("X-Forwarded-For", "198.51.100.99");

        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        filter.doFilter(callbackReq, new MockHttpServletResponse(), (req, res) -> captured.set((HttpServletRequest) req));

        HttpServletRequest wrapped = captured.get();
        assertThat(wrapped).isNotNull();
        assertThat(wrapped.getScheme()).isEqualTo("https");
        assertThat(wrapped.isSecure()).isTrue();
        assertThat(wrapped.getServerName()).isEqualTo("taskpilot952476-taskpilot.hf.space");
        assertThat(wrapped.getServerPort()).isEqualTo(443);
        assertThat(wrapped.getHeader("Host")).isEqualTo("taskpilot952476-taskpilot.hf.space");
        assertThat(Collections.list(wrapped.getHeaders("host")))
                .containsExactly("taskpilot952476-taskpilot.hf.space");
        assertThat(wrapped.getRequestURL().toString())
                .isEqualTo("https://taskpilot952476-taskpilot.hf.space/login/oauth2/code/google");

        // All Spring Security / Spring Web URI builders must agree on the canonical HTTPS callback URI
        assertThat(ServletUriComponentsBuilder.fromRequest(wrapped).replaceQuery(null).build().toUriString())
                .isEqualTo("https://taskpilot952476-taskpilot.hf.space/login/oauth2/code/google");
        assertThat(UriComponentsBuilder.fromUriString(UrlUtils.buildFullRequestUrl(wrapped)).replaceQuery(null).build().toUriString())
                .isEqualTo("https://taskpilot952476-taskpilot.hf.space/login/oauth2/code/google");
        assertThat(UriComponentsBuilder.fromUri(new ServletServerHttpRequest(wrapped).getURI()).replaceQuery(null).build().toUriString())
                .isEqualTo("https://taskpilot952476-taskpilot.hf.space/login/oauth2/code/google");

        // Socket peer IP and X-Forwarded-For remain completely untouched for TrustedClientAddressResolver
        assertThat(wrapped.getRemoteAddr()).isEqualTo("10.0.0.42");
        assertThat(wrapped.getHeader("X-Forwarded-For")).isEqualTo("198.51.100.99");
    }

    @Test
    void supportsNonDefaultPortAndSynthesizesHostHeaderWhenMissing() throws Exception {
        OAuth2Properties props = new OAuth2Properties();
        props.setPublicBaseUrl("https://auth.taskpilot.example:8443");
        props.validate();

        OAuth2PublicOriginFilter filter = new OAuth2PublicOriginFilter(props);
        MockHttpServletRequest initReq = new MockHttpServletRequest("GET", "/oauth2/authorization/github");
        initReq.setScheme("http");
        initReq.setServerName("127.0.0.1");
        initReq.setServerPort(7860);

        AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
        filter.doFilter(initReq, new MockHttpServletResponse(), (req, res) -> captured.set((HttpServletRequest) req));

        HttpServletRequest wrapped = captured.get();
        assertThat(wrapped.getScheme()).isEqualTo("https");
        assertThat(wrapped.getServerName()).isEqualTo("auth.taskpilot.example");
        assertThat(wrapped.getServerPort()).isEqualTo(8443);
        assertThat(wrapped.getHeader("Host")).isEqualTo("auth.taskpilot.example:8443");
        assertThat(Collections.list(wrapped.getHeaderNames())).contains("Host");
        assertThat(ServletUriComponentsBuilder.fromRequest(wrapped).build().toUriString())
                .isEqualTo("https://auth.taskpilot.example:8443/oauth2/authorization/github");
        assertThat(new ServletServerHttpRequest(wrapped).getURI().toString())
                .isEqualTo("https://auth.taskpilot.example:8443/oauth2/authorization/github");
    }

    @Test
    void doesNotWrapNonOAuth2EndpointsOrWhenPublicBaseUrlIsBlank() throws Exception {
        OAuth2Properties configuredProps = new OAuth2Properties();
        configuredProps.setPublicBaseUrl("https://taskpilot952476-taskpilot.hf.space");
        OAuth2PublicOriginFilter configuredFilter = new OAuth2PublicOriginFilter(configuredProps);

        for (String path : List.of("/api/v1/auth/login", "/api/v1/auth/oauth2/exchange", "/actuator/health")) {
            MockHttpServletRequest apiReq = new MockHttpServletRequest("POST", path);
            apiReq.setScheme("http");
            apiReq.setServerName("127.0.0.1");
            apiReq.setServerPort(7860);
            AtomicReference<HttpServletRequest> captured = new AtomicReference<>();
            configuredFilter.doFilter(apiReq, new MockHttpServletResponse(), (req, res) -> captured.set((HttpServletRequest) req));
            assertThat(captured.get()).isSameAs(apiReq);
        }

        OAuth2Properties devProps = new OAuth2Properties();
        devProps.setPublicBaseUrl("");
        OAuth2PublicOriginFilter devFilter = new OAuth2PublicOriginFilter(devProps);
        MockHttpServletRequest devOAuthReq = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        devOAuthReq.setScheme("http");
        devOAuthReq.setServerName("localhost");
        devOAuthReq.setServerPort(8080);

        MockFilterChain chain = new MockFilterChain();
        devFilter.doFilter(devOAuthReq, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).isSameAs(devOAuthReq);
    }

    @Test
    void rejectsInvalidPublicBaseUrlAtStartupValidation() {
        for (String invalid : List.of(
                "https://*.hf.space",
                "ftp://taskpilot.hf.space",
                "https://taskpilot.hf.space/subpath",
                "https://user:pass@taskpilot.hf.space",
                "https://taskpilot.hf.space?foo=bar")) {
            OAuth2Properties props = new OAuth2Properties();
            props.setPublicBaseUrl(invalid);
            assertThatThrownBy(props::validate)
                    .as("Expected startup rejection for public-base-url=%s", invalid)
                    .isInstanceOf(IllegalStateException.class);
        }
    }
}
