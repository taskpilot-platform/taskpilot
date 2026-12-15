package com.taskpilot.projects.meetings.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LiveKitTokenServiceTest {

    private LiveKitTokenService liveKitTokenService;
    private final String apiKey = "test-livekit-api-key";
    private final String apiSecret = "test-livekit-api-secret-key-must-be-at-least-32-bytes";
    private final String livekitUrl = "wss://test.livekit.cloud";

    @BeforeEach
    void setUp() {
        liveKitTokenService = new LiveKitTokenService(new ObjectMapper());
        ReflectionTestUtils.setField(liveKitTokenService, "apiKey", apiKey);
        ReflectionTestUtils.setField(liveKitTokenService, "apiSecret", apiSecret);
        ReflectionTestUtils.setField(liveKitTokenService, "livekitUrl", livekitUrl);
    }

    @Test
    void createAccessToken_generatesValidLiveKitJwt() {
        String roomName = "test-room-123";
        String identity = "user_42";
        String displayName = "Alice Dev";
        boolean isHost = true;
        Map<String, Object> metadata = Map.of("email", "alice@example.com", "role", "PM");

        String jwt = liveKitTokenService.createAccessToken(roomName, identity, displayName, isHost, metadata);

        assertNotNull(jwt);
        assertTrue(jwt.split("\\.").length == 3);

        // Verify with JJWT parser using same signing key
        SecretKey key = Keys.hmacShaKeyFor(apiSecret.getBytes(StandardCharsets.UTF_8));
        Claims claims = Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(jwt)
                .getPayload();

        assertEquals(apiKey, claims.getIssuer());
        assertEquals(identity, claims.getSubject());
        assertEquals(displayName, claims.get("name"));

        @SuppressWarnings("unchecked")
        Map<String, Object> video = (Map<String, Object>) claims.get("video");
        assertNotNull(video);
        assertEquals(roomName, video.get("room"));
        assertEquals(true, video.get("roomJoin"));
        assertEquals(true, video.get("canPublish"));
        assertEquals(true, video.get("canSubscribe"));
        assertEquals(true, video.get("canPublishData"));
        assertNull(video.get("roomAdmin"));
        assertNull(video.get("roomCreate"));
        assertNull(video.get("roomList"));
        assertNull(video.get("roomRecord"));
        assertEquals(300_000L, claims.getExpiration().getTime() - claims.getIssuedAt().getTime());

        assertNotNull(claims.get("metadata"));
        assertTrue(claims.get("metadata").toString().contains("alice@example.com"));
    }

    @Test
    void createAccessToken_participant_hasNoRoomAdmin() {
        String jwt = liveKitTokenService.createAccessToken("room-1", "user_99", "Bob", false, null);

        SecretKey key = Keys.hmacShaKeyFor(apiSecret.getBytes(StandardCharsets.UTF_8));
        Claims claims = Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(jwt)
                .getPayload();

        @SuppressWarnings("unchecked")
        Map<String, Object> video = (Map<String, Object>) claims.get("video");
        assertNotNull(video);
        assertNull(video.get("roomAdmin"));
        assertEquals(true, video.get("roomJoin"));
    }

    @Test
    void createAccessToken_emptyCredentials_refusesJoin() {
        ReflectionTestUtils.setField(liveKitTokenService, "apiKey", "");
        assertThrows(com.taskpilot.infrastructure.exception.BusinessException.class,
                () -> liveKitTokenService.createAccessToken("room-test", "user_1", "Test", false, null));
    }
    @Test
    void webhookRequiresAValidIssuerAndTheExactSignedBody() throws Exception {
        byte[] body = "{\"event\":\"participant_joined\"}".getBytes(StandardCharsets.UTF_8);
        byte[] payloadDigest = java.security.MessageDigest.getInstance("SHA-256").digest(body);
        String signed = Jwts.builder().issuer(apiKey)
                .claim("sha256", java.util.Base64.getEncoder().encodeToString(payloadDigest))
                .expiration(new java.util.Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(apiSecret.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256)
                .compact();

        assertTrue(liveKitTokenService.verifiesWebhook("Bearer " + signed, body));
        assertFalse(liveKitTokenService.verifiesWebhook(signed, "different body".getBytes(StandardCharsets.UTF_8)));
        assertFalse(liveKitTokenService.verifiesWebhook(null, body));
    }

    @Test
    void createRoomServiceToken_roomCreateGrantIncludesRoomCreatePermission() {
        String jwt = liveKitTokenService.createRoomServiceToken("tp-proj-1-m-115", LiveKitTokenService.RoomServiceGrant.ROOM_CREATE);

        SecretKey key = Keys.hmacShaKeyFor(apiSecret.getBytes(StandardCharsets.UTF_8));
        Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(jwt).getPayload();

        @SuppressWarnings("unchecked")
        Map<String, Object> video = (Map<String, Object>) claims.get("video");
        assertNotNull(video);
        assertEquals(true, video.get("roomCreate"));
        assertNull(video.get("roomAdmin"));
    }

    @Test
    void createRoomServiceToken_roomAdminGrantScopesToRoom() {
        String jwt = liveKitTokenService.createRoomServiceToken("tp-proj-1-m-115", LiveKitTokenService.RoomServiceGrant.ROOM_ADMIN);

        SecretKey key = Keys.hmacShaKeyFor(apiSecret.getBytes(StandardCharsets.UTF_8));
        Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(jwt).getPayload();

        @SuppressWarnings("unchecked")
        Map<String, Object> video = (Map<String, Object>) claims.get("video");
        assertNotNull(video);
        assertEquals(true, video.get("roomAdmin"));
        assertEquals("tp-proj-1-m-115", video.get("room"));
        assertNull(video.get("roomCreate"));
    }
}
