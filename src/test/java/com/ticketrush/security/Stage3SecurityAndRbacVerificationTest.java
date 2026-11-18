package com.ticketrush.security;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.ticketrush.AbstractIntegrationTest;
import com.ticketrush.auth.*;
import com.ticketrush.event.EventStatus;
import com.ticketrush.event.dto.EventCreateRequest;
import com.ticketrush.event.dto.EventUpdateRequest;
import com.ticketrush.show.Show;
import com.ticketrush.show.ShowStatus;
import com.ticketrush.show.dto.SeatTierRequest;
import com.ticketrush.show.dto.ShowCreateRequest;
import com.ticketrush.show.dto.ShowUpdateRequest;
import com.ticketrush.ticket.TicketRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class Stage3SecurityAndRbacVerificationTest extends AbstractIntegrationTest {

    @Autowired private AuthService authService;
    @Autowired private TicketRepository ticketRepository;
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
                .claim("email", "test@test.local")
                .claim("role", role)
                .issuer("ticketrush-api")
                .issuedAt(iat)
                .expiresAt(exp)
                .build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    @Test
    @DisplayName("1. Role Injection Defense: Submitted ADMIN role in registration is strictly ignored")
    void registrationRoleInjection_strictlyIgnored() throws Exception {
        String payload = """
            {
                "name": "Attacker",
                "email": "attacker-%s@example.com",
                "password": "Password123!",
                "role": "ADMIN"
            }
        """.formatted(UUID.randomUUID().toString().substring(0, 8));

        mvc.perform(post("/api/v1/auth/register")
                        .contentType(APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("CUSTOMER"));
    }

    @Test
    @DisplayName("2. Login Error Message Equality: Wrong password vs Unknown email return identical error")
    void loginErrorMessages_areIdenticalToPreventEnumeration() {
        String email = "known-user-" + UUID.randomUUID() + "@example.com";
        authService.register(new RegisterRequest("Known User", email, "CorrectPassword123!"));

        assertThatThrownBy(() -> authService.login(new LoginRequest(email, "WrongPassword123!")))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password");

        assertThatThrownBy(() -> authService.login(new LoginRequest("nonexistent-" + UUID.randomUUID() + "@example.com", "SomePassword123!")))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password");
    }

    @Test
    @DisplayName("3. JWT Sweep: Expired, forged, malformed, or missing tokens are rejected with 401")
    void jwtSweep_allInvalidTokensRejectedWith401() throws Exception {
        // Missing Authorization header
        mvc.perform(get("/api/v1/bookings")).andExpect(status().isUnauthorized());

        // Malformed token
        mvc.perform(get("/api/v1/bookings").header("Authorization", "Bearer not-a-valid-jwt-token"))
                .andExpect(status().isUnauthorized());

        // Expired token (5 minutes ago)
        String expired = buildToken(secretBase64, "CUSTOMER", 1L, Duration.ofMinutes(-5));
        mvc.perform(get("/api/v1/bookings").header("Authorization", "Bearer " + expired))
                .andExpect(status().isUnauthorized());

        // Forged signature (different secret key)
        String fakeSecret = Base64.getEncoder().encodeToString("fake-secret-key-32-bytes-long-padding!!".getBytes(StandardCharsets.UTF_8));
        String forged = buildToken(fakeSecret, "ADMIN", 1L, Duration.ofMinutes(15));
        mvc.perform(get("/api/v1/admin/health").header("Authorization", "Bearer " + forged))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("4. Refresh Token Lifecycle: Rotation, Replay Attack Detection & Family Revocation")
    void refreshToken_rotationAndReplayDetection() throws Exception {
        String email = "refresh-test-" + UUID.randomUUID() + "@example.com";
        authService.register(new RegisterRequest("Refresh Tester", email, "Password123!"));
        LoginResponse loginResp = authService.login(new LoginRequest(email, "Password123!"));

        String r1 = loginResp.refreshToken();
        assertThat(r1).isNotBlank();

        // Step 4a: Normal Refresh Rotation (R1 -> R2)
        LoginResponse refreshed1 = authService.refresh(new RefreshRequest(r1));
        String r2 = refreshed1.refreshToken();
        assertThat(r2).isNotBlank().isNotEqualTo(r1);

        // Step 4b: Replay Attack: Attacker attempts to use old revoked token R1
        assertThatThrownBy(() -> authService.refresh(new RefreshRequest(r1)))
                .isInstanceOf(InvalidCredentialsException.class);

        // Step 4c: Family Revocation: Legitimate token R2 must now ALSO be invalidated
        assertThatThrownBy(() -> authService.refresh(new RefreshRequest(r2)))
                .isInstanceOf(InvalidCredentialsException.class);
    }

    @Test
    @DisplayName("5. Concurrent Refresh: 8 concurrent requests with same token -> exactly 1 succeeds")
    void concurrentRefreshToken_exactlyOneSucceeds() throws Exception {
        String email = "concurrent-refresh-" + UUID.randomUUID() + "@example.com";
        authService.register(new RegisterRequest("Concurrent User", email, "Password123!"));
        LoginResponse loginResp = authService.login(new LoginRequest(email, "Password123!"));
        String initialToken = loginResp.refreshToken();

        int concurrency = 8;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch startLatch = new CountDownLatch(1);

        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < concurrency; i++) {
            futures.add(pool.submit(() -> {
                startLatch.await();
                try {
                    authService.refresh(new RefreshRequest(initialToken));
                    return 200;
                } catch (InvalidCredentialsException e) {
                    return 401;
                }
            }));
        }

        startLatch.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : futures) {
            statuses.add(f.get(10, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertThat(statuses.stream().filter(s -> s == 200)).hasSize(1);
        assertThat(statuses.stream().filter(s -> s == 401)).hasSize(concurrency - 1);
    }

    @Test
    @DisplayName("6. Cross-Organizer Ownership Boundary: Alice vs Bob isolation")
    void crossOrganizerOwnership_strictIsolation() throws Exception {
        Fixture aliceFixture = bookedShow(1);
        Long eventId = showRepository.findById(aliceFixture.showId()).orElseThrow().getEvent().getId();
        Long showId = aliceFixture.showId();
        Long venueId = showRepository.findById(showId).orElseThrow().getVenue().getId();

        TestUser bob = createUser(Role.ORGANIZER);

        // 6a. Bob CANNOT edit Alice's event
        mvc.perform(patch("/api/v1/events/{id}", eventId)
                        .header("Authorization", bearer(bob.token()))
                        .contentType(APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new EventUpdateRequest("Bob Hack", null, null, null))))
                .andExpect(status().isForbidden());

        // 6b. Bob CANNOT delete Alice's event
        mvc.perform(delete("/api/v1/events/{id}", eventId)
                        .header("Authorization", bearer(bob.token())))
                .andExpect(status().isForbidden());

        // 6c. Bob CANNOT schedule a show under Alice's event
        mvc.perform(post("/api/v1/shows")
                        .header("Authorization", bearer(bob.token()))
                        .contentType(APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new ShowCreateRequest(
                                eventId, venueId,
                                OffsetDateTime.now().plusDays(2), OffsetDateTime.now().plusHours(1),
                                OffsetDateTime.now().plusDays(1), ShowStatus.SCHEDULED,
                                List.of(new SeatTierRequest("VIP", 1000L, "USD"))))))
                .andExpect(status().isForbidden());

        // 6d. Bob CANNOT read Alice's show sales stats
        mvc.perform(get("/api/v1/organizer/shows/{id}/stats", showId)
                        .header("Authorization", bearer(bob.token())))
                .andExpect(status().isForbidden());

        // 6e. Alice CAN view her own stats
        mvc.perform(get("/api/v1/organizer/shows/{id}/stats", showId)
                        .header("Authorization", bearer(aliceFixture.organizer().token())))
                .andExpect(status().isOk());

        // 6f. ADMIN can access Alice's stats
        TestUser admin = createUser(Role.ADMIN);
        mvc.perform(get("/api/v1/organizer/shows/{id}/stats", showId)
                        .header("Authorization", bearer(admin.token())))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("7. QR Ticket Check-In: Single Admit, Replay Attack Defense & 50 Concurrent Scans")
    void qrCheckIn_singleAdmitAndReplayDefense() throws Exception {
        Fixture f = bookedShow(1);
        String ticketCode = f.codes().get(0);
        Long showId = f.showId();
        TestUser organizer = f.organizer();

        // 7a. First scan -> ADMIT (200 OK)
        mvc.perform(post("/api/v1/shows/{id}/checkin", showId)
                        .header("Authorization", bearer(organizer.token()))
                        .contentType(APPLICATION_JSON)
                        .content("{\"code\":\"%s\"}".formatted(ticketCode)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("ADMIT"));

        // 7b. Second scan (Replay Attack) -> ALREADY_USED (409 Conflict)
        mvc.perform(post("/api/v1/shows/{id}/checkin", showId)
                        .header("Authorization", bearer(organizer.token()))
                        .contentType(APPLICATION_JSON)
                        .content("{\"code\":\"%s\"}".formatted(ticketCode)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.result").value("ALREADY_USED"));

        // 7c. 50 concurrent scans of fresh ticket -> exactly 1 ADMITTED, 49 rejected
        Fixture f2 = bookedShow(1);
        String ticketCode2 = f2.codes().get(0);
        Long showId2 = f2.showId();
        TestUser organizer2 = f2.organizer();

        ExecutorService pool = Executors.newFixedThreadPool(50);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();

        for (int i = 0; i < 50; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return mvc.perform(post("/api/v1/shows/{id}/checkin", showId2)
                                .header("Authorization", bearer(organizer2.token()))
                                .contentType(APPLICATION_JSON)
                                .content("{\"code\":\"%s\"}".formatted(ticketCode2)))
                        .andReturn().getResponse().getStatus();
            }));
        }

        start.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> fu : futures) {
            statuses.add(fu.get(10, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertThat(statuses.stream().filter(s -> s == 200)).hasSize(1);
        assertThat(statuses.stream().filter(s -> s == 409)).hasSize(49);
    }
}
