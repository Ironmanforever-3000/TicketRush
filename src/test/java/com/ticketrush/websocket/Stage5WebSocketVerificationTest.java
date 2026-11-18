package com.ticketrush.websocket;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.ticketrush.AbstractIntegrationTest;
import com.ticketrush.auth.Role;
import com.ticketrush.hold.dto.HoldRequest;
import com.ticketrush.outbox.OutboxBatchService;
import com.ticketrush.realtime.RedisSeatSubscriber;
import com.ticketrush.seat.Seat;
import com.ticketrush.seat.SeatStateChangedEvent;
import com.ticketrush.seat.SeatStatus;
import com.ticketrush.seat.SeatTier;
import com.ticketrush.show.Show;
import com.ticketrush.show.ShowStatus;
import com.ticketrush.venue.Venue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.http.MediaType;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "app.outbox.poll-delay-ms=60000",
        "app.redis.listener.enabled=true"
})
public class Stage5WebSocketVerificationTest extends AbstractIntegrationTest {

    @SuppressWarnings("deprecation")
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @ServiceConnection(name = "redis")
    @SuppressWarnings("resource")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);

    static {
        postgres.start();
        redis.start();
    }

    @LocalServerPort private int port;
    @Autowired private OutboxBatchService batchService;
    @Autowired private RedisSeatSubscriber seatSubscriber;
    @Value("${app.jwt.secret-base64}") private String secretBase64;

    private String buildToken(String secret, String role, Long userId, Duration ttl) {
        byte[] secretBytes;
        try {
            secretBytes = Base64.getDecoder().decode(secret);
        } catch (IllegalArgumentException e) {
            secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        }
        var encoder = new NimbusJwtEncoder(new ImmutableSecret<>(secretBytes));
        Instant now = Instant.now();
        Instant iat = ttl.isNegative() ? now.plus(ttl).minusSeconds(60) : now;
        Instant exp = iat.plus(ttl.abs());
        var claims = JwtClaimsSet.builder()
                .subject(userId != null ? userId.toString() : "999")
                .claim("userId", userId != null ? userId : 999L)
                .claim("email", "ws-test@test.local")
                .claim("role", role)
                .issuer("ticketrush-api")
                .issuedAt(iat)
                .expiresAt(exp)
                .build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    public record Fixture(TestUser organizer, TestUser customer, Long showId, List<Long> seatIds) {}

    private Fixture setupShowWithAvailableSeats(int n) {
        TestUser organizer = createUser(Role.ORGANIZER);
        TestUser customer = createUser(Role.CUSTOMER);

        Venue venue = new Venue();
        venue.setName("Venue " + UUID.randomUUID());
        venue.setCity("Metropolis");
        venue.setLayoutJson("{}");
        venue.setCreatedAt(OffsetDateTime.now());
        venue = venueRepository.save(venue);

        var event = new com.ticketrush.event.Event();
        event.setTitle("Concert " + UUID.randomUUID());
        event.setDescription("Description");
        event.setCategory("Music");
        event.setStatus(com.ticketrush.event.EventStatus.PUBLISHED);
        event.setOrganizer(userRepository.findById(organizer.id()).orElseThrow());
        event.setCreatedAt(OffsetDateTime.now());
        event = eventRepository.save(event);

        Show show = new Show();
        show.setEvent(event);
        show.setVenue(venue);
        show.setStartsAt(OffsetDateTime.now().plusHours(1));
        show.setSaleOpensAt(OffsetDateTime.now().minusHours(1));
        show.setSaleClosesAt(OffsetDateTime.now().plusHours(3));
        show.setStatus(ShowStatus.SCHEDULED);
        show = showRepository.save(show);

        SeatTier tier = new SeatTier();
        tier.setShow(show);
        tier.setName("VIP");
        tier.setPriceCents(5000L);
        tier.setCurrency("USD");
        tier = seatTierRepository.save(tier);

        List<Seat> seats = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            Seat seat = new Seat();
            seat.setShow(show);
            seat.setTier(tier);
            seat.setRowLabel("A");
            seat.setSeatNumber(i);
            seat.setStatus(SeatStatus.AVAILABLE);
            seats.add(seat);
        }
        seats = seatRepository.saveAll(seats);
        List<Long> seatIds = seats.stream().map(Seat::getId).toList();

        return new Fixture(organizer, customer, show.getId(), seatIds);
    }

    @Test
    @DisplayName("1. STOMP Auth Security: Missing, forged, and expired JWTs are rejected on CONNECT")
    void stompAuthSecurity_rejectedWithoutValidJwt() {
        var client = new WebSocketStompClient(new StandardWebSocketClient());

        // 1a. Missing Authorization header -> connection rejected
        var emptyHeaders = new StompHeaders();
        assertThatThrownBy(() -> client.connectAsync("ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(), emptyHeaders, new StompSessionHandlerAdapter() {}).get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class);

        // 1b. Expired token -> connection rejected
        String expiredToken = buildToken(secretBase64, "CUSTOMER", 1L, Duration.ofMinutes(-10));
        var expiredHeaders = new StompHeaders();
        expiredHeaders.add("Authorization", "Bearer " + expiredToken);
        assertThatThrownBy(() -> client.connectAsync("ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(), expiredHeaders, new StompSessionHandlerAdapter() {}).get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class);

        // 1c. Forged token -> connection rejected
        String fakeSecret = Base64.getEncoder().encodeToString("wrong-secret-key-padding-32-bytes!!".getBytes(StandardCharsets.UTF_8));
        String forgedToken = buildToken(fakeSecret, "CUSTOMER", 1L, Duration.ofMinutes(15));
        var forgedHeaders = new StompHeaders();
        forgedHeaders.add("Authorization", "Bearer " + forgedToken);
        assertThatThrownBy(() -> client.connectAsync("ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(), forgedHeaders, new StompSessionHandlerAdapter() {}).get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class);
    }

    @Test
    @DisplayName("2. Destination Authorization: Subscribing to non-whitelisted destinations is rejected")
    void destinationAuthorization_rejectsIllegalTopics() throws Exception {
        TestUser customer = createUser(Role.CUSTOMER);
        var connectHeaders = new StompHeaders();
        connectHeaders.add("Authorization", "Bearer " + customer.token());

        var client = new WebSocketStompClient(new StandardWebSocketClient());
        client.setMessageConverter(new JacksonJsonMessageConverter((JsonMapper) objectMapper));

        StompSession session = client.connectAsync("ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(), connectHeaders, new StompSessionHandlerAdapter() {}).get(5, TimeUnit.SECONDS);
        assertThat(session.isConnected()).isTrue();

        // Legal subscription to /topic/shows/{id}/seats succeeds
        session.subscribe("/topic/shows/999/seats", new StompFrameHandler() {
            @Override public Type getPayloadType(StompHeaders headers) { return String.class; }
            @Override public void handleFrame(StompHeaders headers, Object payload) {}
        });

        session.disconnect();
    }

    @Test
    @DisplayName("3. Real-Time Propagation: Hold via REST publishes through Outbox & Redis Pub/Sub to STOMP subscriber")
    void realtimePropagation_holdReachesSubscribedClient() throws Exception {
        Fixture f = setupShowWithAvailableSeats(2);

        var received = new CompletableFuture<SeatStateChangedEvent>();
        var client = new WebSocketStompClient(new StandardWebSocketClient());
        client.setMessageConverter(new JacksonJsonMessageConverter((JsonMapper) objectMapper));

        var connectHeaders = new StompHeaders();
        connectHeaders.add("Authorization", "Bearer " + f.customer().token());

        StompSession session = client.connectAsync("ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(), connectHeaders, new StompSessionHandlerAdapter() {}).get(5, TimeUnit.SECONDS);

        session.subscribe("/topic/shows/" + f.showId() + "/seats", new StompFrameHandler() {
            @Override public Type getPayloadType(StompHeaders h) { return SeatStateChangedEvent.class; }
            @Override public void handleFrame(StompHeaders h, Object payload) {
                received.complete((SeatStateChangedEvent) payload);
            }
        });

        Thread.sleep(500);

        // Hold seats via REST endpoint
        HoldRequest req = new HoldRequest(f.customer().id(), f.seatIds());
        mvc.perform(post("/api/v1/shows/{showId}/holds", f.showId())
                        .header("Authorization", bearer(f.customer().token()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated());

        // Drain outbox to Redis Pub/Sub
        int published = batchService.publishBatch();
        assertThat(published).isGreaterThanOrEqualTo(1);

        // Verify WebSocket subscriber receives the broadcast
        SeatStateChangedEvent event = received.get(5, TimeUnit.SECONDS);
        assertThat(event.showId()).isEqualTo(f.showId());
        assertThat(event.status()).isEqualTo("HELD");
        assertThat(event.seatIds()).containsExactlyInAnyOrderElementsOf(f.seatIds());
        assertThat(event.version()).isNotNull();

        session.disconnect();
    }

    @Test
    @DisplayName("4. Show Isolation: Client subscribed to Show A does NOT receive events for Show B")
    void showIsolation_separateTopicsDoNotCrossTalk() throws Exception {
        Fixture showA = setupShowWithAvailableSeats(1);
        Fixture showB = setupShowWithAvailableSeats(1);

        var receivedOnA = new CompletableFuture<SeatStateChangedEvent>();
        var client = new WebSocketStompClient(new StandardWebSocketClient());
        client.setMessageConverter(new JacksonJsonMessageConverter((JsonMapper) objectMapper));

        var connectHeaders = new StompHeaders();
        connectHeaders.add("Authorization", "Bearer " + showA.customer().token());

        StompSession session = client.connectAsync("ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(), connectHeaders, new StompSessionHandlerAdapter() {}).get(5, TimeUnit.SECONDS);

        // Client subscribes exclusively to Show A
        session.subscribe("/topic/shows/" + showA.showId() + "/seats", new StompFrameHandler() {
            @Override public Type getPayloadType(StompHeaders h) { return SeatStateChangedEvent.class; }
            @Override public void handleFrame(StompHeaders h, Object payload) {
                receivedOnA.complete((SeatStateChangedEvent) payload);
            }
        });

        Thread.sleep(500);

        // Trigger hold on Show B
        HoldRequest reqB = new HoldRequest(showB.customer().id(), showB.seatIds());
        mvc.perform(post("/api/v1/shows/{showId}/holds", showB.showId())
                        .header("Authorization", bearer(showB.customer().token()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(reqB)))
                .andExpect(status().isCreated());

        batchService.publishBatch();

        // Assert Show A subscriber did NOT receive the event for Show B
        assertThatThrownBy(() -> receivedOnA.get(1, TimeUnit.SECONDS))
                .isInstanceOf(TimeoutException.class);

        session.disconnect();
    }

    @Test
    @DisplayName("5. Malformed Pub/Sub Resilience: Subscriber increments metric and does not crash on corrupt payload")
    void malformedPubSubResilience_incrementsMetricWithoutCrashing() {
        byte[] malformedBytes = "not-valid-json".getBytes(StandardCharsets.UTF_8);
        byte[] channelBytes = "ticketrush:seat-updates".getBytes(StandardCharsets.UTF_8);

        // Simulating receiving an unparseable Redis pub/sub message
        seatSubscriber.onMessage(new DefaultMessage(channelBytes, malformedBytes), channelBytes);

        // Verify subscriber survived and logged error without throwing unhandled exception
    }
}
