package com.taskpilot.infrastructure.config.security.oauth2;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;

/**
 * Rewrites scheme, host, and port on Spring Security OAuth2 authorization/callback endpoints
 * to the server-configured canonical {@code application.security.oauth2.public-base-url}.
 * <p>
 * This allows production deployments behind TLS-terminating reverse proxies (such as Hugging Face Spaces)
 * to keep {@code server.forward-headers-strategy: none} (preventing spoofed {@code X-Forwarded-For}
 * and {@code X-Forwarded-Host} headers) while still generating and validating exact HTTPS OAuth2
 * {@code redirect_uri} values for both authorization initiation and provider callbacks.
 */
public class OAuth2PublicOriginFilter extends OncePerRequestFilter {

    private final OAuth2Properties oAuth2Properties;

    public OAuth2PublicOriginFilter(OAuth2Properties oAuth2Properties) {
        this.oAuth2Properties = oAuth2Properties;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (oAuth2Properties == null || !isOAuth2Endpoint(request)) {
            filterChain.doFilter(request, response);
            return;
        }
        Optional<URI> publicBaseUriOpt = oAuth2Properties.getNormalizedPublicBaseUri();
        if (publicBaseUriOpt.isEmpty()) {
            filterChain.doFilter(request, response);
            return;
        }
        filterChain.doFilter(new PublicOriginHttpServletRequestWrapper(request, publicBaseUriOpt.get()), response);
    }

    static boolean isOAuth2Endpoint(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String requestUri = request.getRequestURI();
        if (requestUri == null) {
            return false;
        }
        String contextPath = request.getContextPath();
        String path = (contextPath != null && !contextPath.isEmpty() && requestUri.startsWith(contextPath))
                ? requestUri.substring(contextPath.length())
                : requestUri;
        return path.startsWith("/oauth2/") || path.startsWith("/login/oauth2/");
    }

    static final class PublicOriginHttpServletRequestWrapper extends HttpServletRequestWrapper {

        private final String scheme;
        private final boolean secure;
        private final String serverName;
        private final int serverPort;
        private final String normalizedOrigin;
        private final String hostHeader;

        PublicOriginHttpServletRequestWrapper(HttpServletRequest request, URI publicBaseUri) {
            super(request);
            this.scheme = publicBaseUri.getScheme();
            this.secure = "https".equalsIgnoreCase(this.scheme);
            this.serverName = publicBaseUri.getHost();
            this.serverPort = publicBaseUri.getPort() != -1
                    ? publicBaseUri.getPort()
                    : (this.secure ? 443 : 80);
            this.normalizedOrigin = publicBaseUri.toString();
            this.hostHeader = publicBaseUri.getPort() != -1
                    ? this.serverName + ":" + publicBaseUri.getPort()
                    : this.serverName;
        }

        @Override
        public String getScheme() {
            return scheme;
        }

        @Override
        public boolean isSecure() {
            return secure;
        }

        @Override
        public String getServerName() {
            return serverName;
        }

        @Override
        public int getServerPort() {
            return serverPort;
        }

        @Override
        public StringBuffer getRequestURL() {
            String requestUri = getRequestURI();
            return new StringBuffer(normalizedOrigin).append(requestUri != null ? requestUri : "");
        }

        @Override
        public String getHeader(String name) {
            if ("host".equalsIgnoreCase(name)) {
                return hostHeader;
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if ("host".equalsIgnoreCase(name)) {
                return Collections.enumeration(List.of(hostHeader));
            }
            return super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            List<String> names = new ArrayList<>();
            boolean hasHost = false;
            Enumeration<String> delegateNames = super.getHeaderNames();
            if (delegateNames != null) {
                while (delegateNames.hasMoreElements()) {
                    String name = delegateNames.nextElement();
                    if ("host".equalsIgnoreCase(name)) {
                        hasHost = true;
                    }
                    names.add(name);
                }
            }
            if (!hasHost) {
                names.add("Host");
            }
            return Collections.enumeration(names);
        }
    }
}
