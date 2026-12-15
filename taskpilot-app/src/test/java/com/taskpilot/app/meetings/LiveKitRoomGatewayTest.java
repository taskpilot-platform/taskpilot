package com.taskpilot.app.meetings;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.taskpilot.projects.meetings.service.LiveKitTokenService;
import com.taskpilot.projects.meetings.service.MeetingRoomGateway;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.SecretKey;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class LiveKitRoomGatewayTest {

    private static final String API_KEY = "test-livekit-api-key";
    private static final String API_SECRET = "test-livekit-api-secret-key-must-be-at-least-32-bytes";

    private HttpServer server;
    private LiveKitRoomGateway gateway;
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastAuthHeader = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicInteger responseStatus = new AtomicInteger(200);
    private final AtomicReference<String> responseBody = new AtomicReference<>("{}");

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/twirp/livekit.RoomService/", exchange -> {
            lastPath.set(exchange.getRequestURI().getPath());
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] payload = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus.get(), payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();

        ObjectMapper mapper = new ObjectMapper();
        LiveKitTokenService tokenService = new LiveKitTokenService(mapper);
        ReflectionTestUtils.setField(tokenService, "apiKey", API_KEY);
        ReflectionTestUtils.setField(tokenService, "apiSecret", API_SECRET);
        ReflectionTestUtils.setField(tokenService, "livekitUrl", "ws://127.0.0.1:" + server.getAddress().getPort());
        gateway = new LiveKitRoomGateway(tokenService, mapper);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void terminateRoomSendsDeleteRoomWithRoomCreateGrant() {
        MeetingRoomGateway.Outcome outcome = gateway.terminateRoom("tp-proj-1-m-115");

        assertEquals(MeetingRoomGateway.Outcome.SUCCESS, outcome);
        assertEquals("/twirp/livekit.RoomService/DeleteRoom", lastPath.get());
        assertTrue(lastBody.get().contains("\"room\":\"tp-proj-1-m-115\""));

        Map<String, Object> video = parseVideoGrants(lastAuthHeader.get());
        assertEquals(true, video.get("roomCreate"), "LiveKit DeleteRoom requires roomCreate=true grant");
    }

    @Test
    void listParticipantsSendsRoomAdminGrantScopedToRoom() {
        responseBody.set("{\"participants\":[{\"identity\":\"user_7\",\"sid\":\"PA_123\"}]}");

        MeetingRoomGateway.Participants result = gateway.listParticipants("tp-proj-1-m-115");

        assertEquals(MeetingRoomGateway.Outcome.SUCCESS, result.outcome());
        assertEquals(1, result.values().size());
        assertEquals("/twirp/livekit.RoomService/ListParticipants", lastPath.get());

        Map<String, Object> video = parseVideoGrants(lastAuthHeader.get());
        assertEquals(true, video.get("roomAdmin"));
        assertEquals("tp-proj-1-m-115", video.get("room"));
        assertNull(video.get("roomCreate"));
    }

    @Test
    void terminateRoomMapsNotFoundPermanentAndRetryableResponses() {
        responseStatus.set(404);
        responseBody.set("{\"code\":\"not_found\",\"msg\":\"requested room does not exist\"}");
        assertEquals(MeetingRoomGateway.Outcome.NOT_FOUND, gateway.terminateRoom("tp-proj-1-m-115"));

        responseStatus.set(403);
        responseBody.set("{\"code\":\"permission_denied\",\"msg\":\"insufficient permissions\"}");
        assertEquals(MeetingRoomGateway.Outcome.PERMANENT, gateway.terminateRoom("tp-proj-1-m-115"));

        responseStatus.set(503);
        responseBody.set("{\"code\":\"unavailable\",\"msg\":\"temporarily unavailable\"}");
        assertEquals(MeetingRoomGateway.Outcome.RETRYABLE, gateway.terminateRoom("tp-proj-1-m-115"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseVideoGrants(String authHeader) {
        assertNotNull(authHeader);
        assertTrue(authHeader.startsWith("Bearer "));
        String jwt = authHeader.substring("Bearer ".length());
        SecretKey key = Keys.hmacShaKeyFor(API_SECRET.getBytes(StandardCharsets.UTF_8));
        Claims claims = Jwts.parser().verifyWith(key).requireIssuer(API_KEY).build().parseSignedClaims(jwt).getPayload();
        Map<String, Object> video = (Map<String, Object>) claims.get("video");
        assertNotNull(video);
        return video;
    }
}
