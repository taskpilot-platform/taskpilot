package com.taskpilot.app.security;

import com.taskpilot.app.TaskPilotApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class OAuth2CallbackAndStartupIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg17")
            .withDatabaseName("oauth2_app_callback")
            .withUsername("test")
            .withPassword("test");

    @Test
    @Timeout(180)
    void realSpringSecurityOAuth2LifecycleSupportsTwoTabsCrossInstanceAndCorsEnforcement() throws Exception {
        String[] args1 = buildIsolatedArgs();
        String[] args2 = buildIsolatedArgs();

        try (var ctx1 = SpringApplication.run(TaskPilotApplication.class, args1);
             var ctx2 = SpringApplication.run(TaskPilotApplication.class, args2)) {

            int port1 = ((WebServerApplicationContext) ctx1).getWebServer().getPort();
            int port2 = ((WebServerApplicationContext) ctx2).getWebServer().getPort();
            JdbcTemplate jdbc = ctx1.getBean(JdbcTemplate.class);
            HttpClient http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();

            // 1. Initiate two simultaneous OAuth2 tabs on instance 1 using an RFC 6265 path-matching cookie jar
            int ingressPort = 18080;
            Rfc6265CookieJar cookieJar = new Rfc6265CookieJar();

            RawHttpResponse initTab1 = sendGetWithHost(
                    port1, ingressPort, "/oauth2/authorization/google", cookieJar.headerForPath("/oauth2/authorization/google"));
            assertThat(initTab1.statusCode()).isEqualTo(302);
            String state1 = extractQueryParam(initTab1.firstHeader("Location"), "state");
            cookieJar.applySetCookies(initTab1.headers("Set-Cookie"));
            assertThat(cookieJar.headerForPath("/oauth2/authorization/google")).contains("tp_oauth2_req_");

            RawHttpResponse initTab2 = sendGetWithHost(
                    port1, ingressPort, "/oauth2/authorization/google", cookieJar.headerForPath("/oauth2/authorization/google"));
            assertThat(initTab2.statusCode()).isEqualTo(302);
            String state2 = extractQueryParam(initTab2.firstHeader("Location"), "state");
            cookieJar.applySetCookies(initTab2.headers("Set-Cookie"));
            assertThat(state2).isNotEqualTo(state1);

            Long pendingBefore = jdbc.queryForObject(
                    "SELECT count(*) FROM public.oauth2_authorization_requests WHERE consumed_at IS NULL",
                    Long.class);
            assertThat(pendingBefore).isEqualTo(2L);

            // 1b. With max-pending-cookies-per-browser=2, initiating a 3rd active tab is blocked because RFC 6265 sends both cookies
            RawHttpResponse initTab3Flood = sendGetWithHost(
                    port1, ingressPort, "/oauth2/authorization/google", cookieJar.headerForPath("/oauth2/authorization/google"));
            assertThat(initTab3Flood.statusCode()).isGreaterThanOrEqualTo(400);
            Long pendingAfterFlood = jdbc.queryForObject(
                    "SELECT count(*) FROM public.oauth2_authorization_requests WHERE consumed_at IS NULL",
                    Long.class);
            assertThat(pendingAfterFlood).isEqualTo(2L);

            // 1c. Mismatched port callback must be rejected without burning tab 1's valid DB state
            String encodedState1 = URLEncoder.encode(state1, StandardCharsets.UTF_8);
            RawHttpResponse wrongPortTab1 = sendGetWithHost(
                    port2, 9999,
                    "/login/oauth2/code/google?error=access_denied&state=" + encodedState1,
                    cookieJar.headerForPath("/login/oauth2/code/google"));
            assertThat(wrongPortTab1.statusCode()).isEqualTo(302);
            assertThat(wrongPortTab1.firstHeader("Location"))
                    .isEqualTo("http://localhost:5173/auth/callback?error=invalid_state");
            Long pendingAfterWrongPort = jdbc.queryForObject(
                    "SELECT count(*) FROM public.oauth2_authorization_requests WHERE consumed_at IS NULL",
                    Long.class);
            assertThat(pendingAfterWrongPort).isEqualTo(2L);

            // 2. Callback for tab 1 hits instance 2 (cross-instance!), sending RFC 6265 jar cookies.
            // Uses error=access_denied so OAuth2LoginAuthenticationFilter consumes the DB row before
            // OAuth2LoginAuthenticationProvider fails fast locally with zero external provider HTTP calls.
            RawHttpResponse callbackTab1 = sendGetWithHost(
                    port2, ingressPort,
                    "/login/oauth2/code/google?error=access_denied&state=" + encodedState1,
                    cookieJar.headerForPath("/login/oauth2/code/google"));
            assertThat(callbackTab1.statusCode()).isEqualTo(302);
            String redirect1 = callbackTab1.firstHeader("Location");
            assertThat(redirect1).isEqualTo("http://localhost:5173/auth/callback?error=access_denied");
            String staleCookie1Header = cookieJar.headerForPath("/login/oauth2/code/google");
            cookieJar.applySetCookies(callbackTab1.headers("Set-Cookie"));

            Long pendingAfterTab1 = jdbc.queryForObject(
                    "SELECT count(*) FROM public.oauth2_authorization_requests WHERE consumed_at IS NULL",
                    Long.class);
            assertThat(pendingAfterTab1).isEqualTo(1L);

            // 3. Replaying tab 1 callback (even with previously captured cookie) fails as invalid_state
            RawHttpResponse replayTab1 = sendGetWithHost(
                    port2, ingressPort,
                    "/login/oauth2/code/google?error=access_denied&state=" + encodedState1,
                    staleCookie1Header);
            assertThat(replayTab1.statusCode()).isEqualTo(302);
            assertThat(replayTab1.firstHeader("Location"))
                    .isEqualTo("http://localhost:5173/auth/callback?error=invalid_state");

            // 4. Tab 2 callback still succeeds in reaching OAuth2LoginAuthenticationFilter on instance 1
            String encodedState2 = URLEncoder.encode(state2, StandardCharsets.UTF_8);
            RawHttpResponse callbackTab2 = sendGetWithHost(
                    port1, ingressPort,
                    "/login/oauth2/code/google?error=access_denied&state=" + encodedState2,
                    cookieJar.headerForPath("/login/oauth2/code/google"));
            assertThat(callbackTab2.statusCode()).isEqualTo(302);
            assertThat(callbackTab2.firstHeader("Location"))
                    .isEqualTo("http://localhost:5173/auth/callback?error=access_denied");
            cookieJar.applySetCookies(callbackTab2.headers("Set-Cookie"));

            Long pendingFinal = jdbc.queryForObject(
                    "SELECT count(*) FROM public.oauth2_authorization_requests WHERE consumed_at IS NULL",
                    Long.class);
            assertThat(pendingFinal).isZero();

            // 5. Real HTTP CORS enforcement: allowed origin vs hostile origin
            HttpResponse<String> allowedCors = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port1 + "/actuator/health"))
                            .header("Origin", "http://localhost:5173")
                            .header("Access-Control-Request-Method", "GET")
                            .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(allowedCors.headers().firstValue("Access-Control-Allow-Origin"))
                    .contains("http://localhost:5173");
            assertThat(allowedCors.headers().firstValue("Access-Control-Allow-Credentials")).isEmpty();

            HttpResponse<String> hostileCors = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port1 + "/actuator/health"))
                            .header("Origin", "https://evil.attacker.invalid")
                            .header("Access-Control-Request-Method", "GET")
                            .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(hostileCors.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        }
    }

    @Test
    @Timeout(180)
    void prodPublicBaseUrlProducesHttpsRedirectUriAndAcceptsPlainHttpProxyCallbackWhenForwardHeadersDisabled()
            throws Exception {
        List<String> argList = new ArrayList<>(List.of(buildIsolatedArgs()));
        argList.removeIf(a -> a.startsWith("--application.security.oauth2.github.client-id=")
                || a.startsWith("--application.security.oauth2.github.client-secret="));
        argList.add("--server.forward-headers-strategy=none");
        argList.add("--application.security.oauth2.public-base-url=https://taskpilot952476-taskpilot.hf.space");
        argList.add("--application.security.oauth2.success-redirect-uri=https://taskpilot-platform.netlify.app/auth/callback");
        argList.add("--application.security.oauth2.allowed-redirect-origins=https://taskpilot-platform.netlify.app");
        argList.add("--application.security.oauth2.cookie-secure=true");
        argList.add("--application.security.oauth2.github.client-id=dummy-github-client-id");
        argList.add("--application.security.oauth2.github.client-secret=dummy-github-client-secret");

        try (var ctx = SpringApplication.run(TaskPilotApplication.class, argList.toArray(String[]::new))) {
            int port = ((WebServerApplicationContext) ctx).getWebServer().getPort();
            JdbcTemplate jdbc = ctx.getBean(JdbcTemplate.class);
            jdbc.update("DELETE FROM public.oauth2_authorization_requests");

            Rfc6265CookieJar cookieJar = new Rfc6265CookieJar();

            // Simulate Hugging Face Spaces TLS-terminating proxy forwarding plain HTTP to port 7860,
            // including hostile forwarding headers that must be ignored.
            RawHttpResponse googleInit = sendGetWithExtraHeaders(
                    port, 7860, "/oauth2/authorization/google",
                    cookieJar.headerForPath("/oauth2/authorization/google"),
                    List.of("X-Forwarded-Proto: http", "X-Forwarded-Host: evil.attacker.invalid"));
            assertThat(googleInit.statusCode()).isEqualTo(302);
            String googleLocation = googleInit.firstHeader("Location");
            assertThat(googleLocation).startsWith("https://accounts.google.com/");
            assertThat(extractQueryParam(googleLocation, "redirect_uri"))
                    .isEqualTo("https://taskpilot952476-taskpilot.hf.space/login/oauth2/code/google");
            String googleState = extractQueryParam(googleLocation, "state");
            cookieJar.applySetCookies(googleInit.headers("Set-Cookie"));

            RawHttpResponse githubInit = sendGetWithExtraHeaders(
                    port, 7860, "/oauth2/authorization/github",
                    cookieJar.headerForPath("/oauth2/authorization/github"),
                    List.of("X-Forwarded-Proto: http", "X-Forwarded-Host: evil.attacker.invalid"));
            assertThat(githubInit.statusCode()).isEqualTo(302);
            String githubLocation = githubInit.firstHeader("Location");
            assertThat(githubLocation).startsWith("https://github.com/login/oauth/authorize");
            assertThat(extractQueryParam(githubLocation, "redirect_uri"))
                    .isEqualTo("https://taskpilot952476-taskpilot.hf.space/login/oauth2/code/github");

            // Callback arrives over plain HTTP from HF proxy -> must match canonical HTTPS stored redirect_uri
            String encodedState = URLEncoder.encode(googleState, StandardCharsets.UTF_8);
            RawHttpResponse callback = sendGetWithExtraHeaders(
                    port, 7860,
                    "/login/oauth2/code/google?error=access_denied&state=" + encodedState,
                    cookieJar.headerForPath("/login/oauth2/code/google"),
                    List.of("X-Forwarded-Proto: http", "X-Forwarded-Host: evil.attacker.invalid"));
            assertThat(callback.statusCode()).isEqualTo(302);
            assertThat(callback.firstHeader("Location"))
                    .isEqualTo("https://taskpilot-platform.netlify.app/auth/callback?error=access_denied");

            Long remainingGoogle = jdbc.queryForObject(
                    "SELECT count(*) FROM public.oauth2_authorization_requests WHERE provider = 'google' AND consumed_at IS NULL",
                    Long.class);
            assertThat(remainingGoogle).isZero();
        }
    }

    private static String[] buildIsolatedArgs() {
        return new String[] {
                "--spring.profiles.active=dev",
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=test",
                "--spring.datasource.password=test",
                "--spring.flyway.url=" + postgres.getJdbcUrl(),
                "--spring.flyway.user=test",
                "--spring.flyway.password=test",
                "--spring.jpa.hibernate.ddl-auto=none",
                "--spring.output.ansi.enabled=never",
                "--application.security.jwt.secret-key=taskpilot-test-only-oauth2-callback-jwt-signing-key-2026",
                "--application.security.oauth2.google.client-id=dummy-google-client-id",
                "--application.security.oauth2.google.client-secret=dummy-google-client-secret",
                "--application.security.oauth2.github.client-id=",
                "--application.security.oauth2.github.client-secret=",
                "--application.security.oauth2.max-pending-cookies-per-browser=2",
                "--ai.gemini.api-key=local-dummy-not-a-secret",
                "--ai.gemini.api-keys=",
                "--ai.groq.enabled=false",
                "--ai.groq.api-key=",
                "--ai.groq.api-keys=",
                "--ai.openrouter.enabled=false",
                "--ai.openrouter.api-key=",
                "--ai.openrouter.api-keys=",
                "--google.drive.client-id=",
                "--google.drive.client-secret=",
                "--google.drive.refresh-token=",
                "--onesignal.app-id=",
                "--onesignal.api-key=",
                "--livekit.api-key=local-dummy",
                "--livekit.api-secret=local-dummy",
                "--supabase.s3.endpoint=http://127.0.0.1:9",
                "--supabase.s3.access-key=local-dummy",
                "--supabase.s3.secret-key=local-dummy",
                "--application.security.jwt.blocklist.provider=memory",
                "--application.security.password-reset.rate-limit.provider=memory",
                "--rag.embedding.poll-interval-ms=86400000",
                "--decorator.datasource.p6spy.enable-logging=false",
                "--logging.level.root=WARN"
        };
    }

    private static RawHttpResponse sendGetWithHost(int targetPort, int externalPort, String pathAndQuery, String cookieHeader)
            throws Exception {
        return sendGetWithExtraHeaders(targetPort, externalPort, pathAndQuery, cookieHeader, List.of());
    }

    private static RawHttpResponse sendGetWithExtraHeaders(
            int targetPort,
            int externalPort,
            String pathAndQuery,
            String cookieHeader,
            List<String> extraHeaders)
            throws Exception {
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n");
        req.append("Host: 127.0.0.1:").append(externalPort).append("\r\n");
        if (cookieHeader != null && !cookieHeader.isBlank()) {
            req.append("Cookie: ").append(cookieHeader).append("\r\n");
        }
        for (String extra : extraHeaders) {
            req.append(extra).append("\r\n");
        }
        req.append("Connection: close\r\n\r\n");

        try (Socket socket = new Socket("127.0.0.1", targetPort)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) != -1) {
                buf.write(chunk, 0, n);
            }
            String raw = buf.toString(StandardCharsets.ISO_8859_1);
            int headerEnd = raw.indexOf("\r\n\r\n");
            String head = headerEnd >= 0 ? raw.substring(0, headerEnd) : raw;
            String[] lines = head.split("\r\n");
            int status = Integer.parseInt(lines[0].split(" ", 3)[1]);
            List<String[]> headers = new ArrayList<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    headers.add(new String[] {
                            lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            lines[i].substring(colon + 1).trim()
                    });
                }
            }
            return new RawHttpResponse(status, headers);
        }
    }

    private record RawHttpResponse(int statusCode, List<String[]> rawHeaders) {
        String firstHeader(String name) {
            String key = name.toLowerCase(Locale.ROOT);
            return rawHeaders.stream()
                    .filter(h -> h[0].equals(key))
                    .map(h -> h[1])
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Missing header: " + name));
        }

        List<String> headers(String name) {
            String key = name.toLowerCase(Locale.ROOT);
            return rawHeaders.stream()
                    .filter(h -> h[0].equals(key))
                    .map(h -> h[1])
                    .toList();
        }
    }

    private static final class Rfc6265CookieJar {
        private record Entry(String name, String value, String path) {}

        private final Map<String, Entry> store = new LinkedHashMap<>();

        void applySetCookies(List<String> setCookieHeaders) {
            for (String header : setCookieHeaders) {
                String[] parts = header.split(";");
                String nv = parts[0];
                int eq = nv.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String name = nv.substring(0, eq).trim();
                String value = nv.substring(eq + 1).trim();
                String path = "/";
                boolean expire = false;
                for (int i = 1; i < parts.length; i++) {
                    String attr = parts[i].trim();
                    if (attr.regionMatches(true, 0, "Path=", 0, 5)) {
                        path = attr.substring(5).trim();
                    } else if (attr.equalsIgnoreCase("Max-Age=0")) {
                        expire = true;
                    }
                }
                if (expire) {
                    store.remove(name + "|" + path);
                } else {
                    store.put(name + "|" + path, new Entry(name, value, path));
                }
            }
        }

        String headerForPath(String requestPath) {
            return store.values().stream()
                    .filter(e -> matchesPath(requestPath, e.path()))
                    .map(e -> e.name() + "=" + e.value())
                    .reduce((a, b) -> a + "; " + b)
                    .orElse(null);
        }

        private static boolean matchesPath(String requestPath, String cookiePath) {
            if ("/".equals(cookiePath) || requestPath.equals(cookiePath)) {
                return true;
            }
            if (!requestPath.startsWith(cookiePath)) {
                return false;
            }
            return cookiePath.endsWith("/") || requestPath.charAt(cookiePath.length()) == '/';
        }
    }

    private static String extractQueryParam(String url, String key) {
        URI uri = URI.create(url);
        for (String pair : uri.getRawQuery().split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        throw new IllegalStateException("Missing query param " + key);
    }
}
