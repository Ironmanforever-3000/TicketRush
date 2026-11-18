package com.ticketrush.ratelimit;

import com.ticketrush.AbstractIntegrationTest;
import com.ticketrush.auth.Role;
import com.ticketrush.hold.dto.HoldRequest;
import com.ticketrush.seat.Seat;
import com.ticketrush.seat.SeatStatus;
import com.ticketrush.seat.SeatTier;
import com.ticketrush.show.Show;
import com.ticketrush.show.ShowStatus;
import com.ticketrush.venue.Venue;
import com.ticketrush.waitingroom.WaitingRoomService;
import com.ticketrush.waitingroom.WaitingRoomTokenService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class Stage6RateLimitAndQuotaVerificationTest extends AbstractIntegrationTest {

    @Autowired
    private RateLimitService rateLimitService;

    @Autowired
    private WaitingRoomService waitingRoomService;

    @Autowired
    private WaitingRoomTokenService tokenService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    @Test
    @DisplayName("Stage 6.1: Token bucket basics - exhaust capacity, verify 429 headers and refill")
    void testTokenBucketBasicsExhaustionAndRefill() throws Exception {
        String testKey = "ticketrush:ratelimit:test:basic:" + UUID.randomUUID();
        RateLimitPolicy testPolicy = new RateLimitPolicy("test-policy", 3, 5.0, 1, IdentityStrategy.USER_OR_IP);

        // 1. Consume all 3 tokens
        RateLimitResult r1 = rateLimitService.consume(testKey, testPolicy);
        RateLimitResult r2 = rateLimitService.consume(testKey, testPolicy);
        RateLimitResult r3 = rateLimitService.consume(testKey, testPolicy);

        assertThat(r1.allowed()).isTrue();
        assertThat(r2.allowed()).isTrue();
        assertThat(r3.allowed()).isTrue();
        assertThat(r3.remaining()).isZero();

        // 2. 4th attempt should be rejected
        RateLimitResult r4 = rateLimitService.consume(testKey, testPolicy);
        assertThat(r4.allowed()).isFalse();
        assertThat(r4.retryAfterSeconds()).isGreaterThanOrEqualTo(1);

        // 3. Test HTTP layer headers using mock request with login policy (capacity 5)
        // Send requests with a unique test client IP via X-Forwarded-For or direct
        TestUser customer = createUser(Role.CUSTOMER);
        String uniqueEmail = "rl-test-" + UUID.randomUUID() + "@test.local";
        // Create an event for testing endpoint
        Venue venue = createVenue("Venue RL");
        var event = createEvent(customer, venue, "Event RL");
        Show show = createShow(event, venue);
        SeatTier tier = createTier(show, "Standard", 2000L);
        List<Seat> seats = createSeats(show, tier, 10);

        // Rapidly call holds endpoint as customer until capacity (5) is exhausted
        for (int i = 0; i < 5; i++) {
            mvc.perform(post("/api/v1/shows/{showId}/holds", show.getId())
                    .header("Authorization", bearer(customer.token()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(new HoldRequest(customer.id(), List.of(seats.get(i).getId())))))
                    .andReturn();
        }

        // 6th call must yield 429 with strict headers
        MvcResult rejectedResult = mvc.perform(post("/api/v1/shows/{showId}/holds", show.getId())
                .header("Authorization", bearer(customer.token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new HoldRequest(customer.id(), List.of(seats.get(5).getId())))))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("X-RateLimit-Limit", "5"))
                .andExpect(header().exists("X-RateLimit-Remaining"))
                .andExpect(header().exists("X-RateLimit-Reset"))
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.error.code").value("RATE_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.error.message").value("Too many requests. Please slow down and try again."))
                .andReturn();

        String retryAfterHeader = rejectedResult.getResponse().getHeader("Retry-After");
        assertThat(Long.parseLong(retryAfterHeader)).isGreaterThanOrEqualTo(1L);

        // 4. Refill verification on the micro policy
        Thread.sleep(300); // 300ms with refillRate=5.0 gives 1.5 tokens
        RateLimitResult refilled = rateLimitService.consume(testKey, testPolicy);
        assertThat(refilled.allowed()).isTrue();
    }

    @Test
    @DisplayName("Stage 6.3: Business quotas under concurrency - 10 threads racing at 5/6 seats, exactly 1 succeeds")
    void testBusinessQuotaUnderConcurrency() throws Exception {
        TestUser organizer = createUser(Role.ORGANIZER);
        TestUser customer = createUser(Role.CUSTOMER);

        Venue venue = createVenue("Venue Quota");
        var event = createEvent(organizer, venue, "Concert Quota");
        Show show = createShow(event, venue);
        SeatTier tier = createTier(show, "VIP", 5000L);
        List<Seat> seats = createSeats(show, tier, 20);

        Long showId = show.getId();

        // Seed 5 held seats for customer (starts at 5/6 quota limit)
        List<Long> initialSeats = seats.subList(0, 5).stream().map(Seat::getId).toList();
        mvc.perform(post("/api/v1/shows/{showId}/holds", showId)
                .header("Authorization", bearer(customer.token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new HoldRequest(customer.id(), initialSeats))))
                .andExpect(status().isCreated());

        // Ensure the rate limiter does not throttle the 10 concurrent racers, so we test pure DB advisory locking
        String rateLimitKey = "ticketrush:ratelimit:holds:user:" + customer.email();
        redisTemplate.opsForHash().put(rateLimitKey, "tokens", "20");
        redisTemplate.opsForHash().put(rateLimitKey, "lastRefill", String.valueOf(System.currentTimeMillis()));

        // 10 concurrent threads racing to hold 1 additional seat each (seats 5 to 14)
        var pool = Executors.newFixedThreadPool(10);
        var go = new CountDownLatch(1);
        var successes = new AtomicInteger();
        var quotaConflicts = new AtomicInteger();
        var rateLimitRejections = new AtomicInteger();

        var futures = IntStream.range(5, 15).mapToObj(i -> {
            Long candidateSeatId = seats.get(i).getId();
            return pool.submit(() -> {
                try {
                    go.await();
                    HoldRequest req = new HoldRequest(customer.id(), List.of(candidateSeatId));
                    int status = mvc.perform(post("/api/v1/shows/{showId}/holds", showId)
                            .header("Authorization", bearer(customer.token()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(req)))
                            .andReturn()
                            .getResponse()
                            .getStatus();
                    if (status == 201) {
                        successes.incrementAndGet();
                    } else if (status == 409) {
                        quotaConflicts.incrementAndGet();
                    } else if (status == 429) {
                        rateLimitRejections.incrementAndGet();
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return null;
            });
        }).toList();

        go.countDown();
        for (var f : futures) {
            f.get();
        }

        // Exactly 1 additional seat allowed -> Total held = 6 (limit enforced by pg_advisory_xact_lock)
        // Never 2 or more successes under 10 concurrent threads
        assertThat(successes.get()).isEqualTo(1);
        assertThat(quotaConflicts.get()).isGreaterThanOrEqualTo(1);
        assertThat(successes.get() + quotaConflicts.get() + rateLimitRejections.get()).isEqualTo(10);
    }

    @Test
    @DisplayName("Stage 6.4: Redis outage behavior - fail-closed (503) for holds/login vs fail-open (200) for events")
    void testRedisOutageFailClosedVsFailOpen() throws Exception {
        // Test interceptor error handling logic directly
        ClientIpResolver ipResolver = new ClientIpResolver(List.of());
        tools.jackson.databind.ObjectMapper mapper = new tools.jackson.databind.ObjectMapper();

        // Create a faulty service simulating Redis outage
        RateLimitService brokenService = new RateLimitService(redisTemplate) {
            @Override
            public RateLimitResult consume(String key, RateLimitPolicy policy) {
                throw new org.springframework.data.redis.RedisConnectionFailureException("Simulated Redis connection failure");
            }
        };

        RateLimitInterceptor interceptor = new RateLimitInterceptor(
                brokenService,
                new RateLimitConfig().rateLimitPolicies(),
                new RateLimitConfig().routeRateLimitRules(),
                ipResolver,
                meterRegistry,
                mapper
        );

        // 1. Holds endpoint (fail-closed policy) -> must return false and 503 SERVICE_UNAVAILABLE
        org.springframework.mock.web.MockHttpServletRequest holdReq = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/v1/shows/1/holds");
        org.springframework.mock.web.MockHttpServletResponse holdRes = new org.springframework.mock.web.MockHttpServletResponse();

        boolean holdAllowed = interceptor.preHandle(holdReq, holdRes, new Object());
        assertThat(holdAllowed).isFalse();
        assertThat(holdRes.getStatus()).isEqualTo(503);
        assertThat(holdRes.getContentAsString()).contains("SERVICE_UNAVAILABLE");

        // 2. Events endpoint (fail-open policy) -> must return true (proceed)
        org.springframework.mock.web.MockHttpServletRequest eventsReq = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/events");
        org.springframework.mock.web.MockHttpServletResponse eventsRes = new org.springframework.mock.web.MockHttpServletResponse();

        boolean eventsAllowed = interceptor.preHandle(eventsReq, eventsRes, new Object());
        assertThat(eventsAllowed).isTrue();
    }

    @Test
    @DisplayName("Stage 6.5: Waiting room - sequential tie-free ZRANK, batch admission, single-use token replay rejection")
    void testWaitingRoomSequentialRanksBatchAdmissionAndReplayRejection() {
        Long showId = 77700L + System.currentTimeMillis() % 1000;
        int userCount = 50;

        // 1. Join 50 simulated users into the queue
        List<Long> sequenceNumbers = new ArrayList<>();
        for (long u = 1; u <= userCount; u++) {
            long seq = waitingRoomService.joinQueue(showId, u);
            sequenceNumbers.add(seq);
        }

        // Verify strictly sequential sequence numbers
        for (int i = 0; i < userCount; i++) {
            assertThat(sequenceNumbers.get(i)).isEqualTo(i + 1L);
        }

        // Verify tie-free sequential queue positions (ZRANK + 1)
        for (long u = 1; u <= userCount; u++) {
            Long pos = waitingRoomService.getQueuePosition(showId, u);
            assertThat(pos).isEqualTo(u);
        }

        // 2. Admit batch of 20 users
        List<WaitingRoomService.AdmittedUser> batch1 = waitingRoomService.admitNextBatch(showId, 20);
        assertThat(batch1).hasSize(20);
        for (int i = 0; i < 20; i++) {
            assertThat(batch1.get(i).userId()).isEqualTo((long) (i + 1));
            assertThat(batch1.get(i).token()).isNotBlank();
        }

        // User 21 should now be at position 1 in the queue
        Long posUser21 = waitingRoomService.getQueuePosition(showId, 21L);
        assertThat(posUser21).isEqualTo(1L);

        // 3. Token validation and single-use replay protection
        String tokenUser1 = batch1.get(0).token();

        // First use: Valid
        boolean firstValidation = waitingRoomService.validateToken(tokenUser1, showId, 1L);
        assertThat(firstValidation).isTrue();

        // Second use (replay attack): Invalid / Rejected
        boolean replayValidation = waitingRoomService.validateToken(tokenUser1, showId, 1L);
        assertThat(replayValidation).isFalse();

        // Wrong show or wrong user: Invalid
        boolean wrongUserValidation = waitingRoomService.validateToken(batch1.get(1).token(), showId, 9999L);
        assertThat(wrongUserValidation).isFalse();
    }

    private Venue createVenue(String name) {
        Venue v = new Venue();
        v.setName(name + " " + UUID.randomUUID());
        v.setCity("Metropolis");
        v.setLayoutJson("{\"rows\":[{\"label\":\"A\",\"seats\":20,\"tier\":\"Standard\"}]}");
        v.setCreatedAt(OffsetDateTime.now());
        return venueRepository.save(v);
    }

    private com.ticketrush.event.Event createEvent(TestUser organizer, Venue venue, String title) {
        var e = new com.ticketrush.event.Event();
        e.setTitle(title + " " + UUID.randomUUID());
        e.setDescription("Description");
        e.setCategory("Music");
        e.setStatus(com.ticketrush.event.EventStatus.PUBLISHED);
        e.setOrganizer(userRepository.findById(organizer.id()).orElseThrow());
        e.setCreatedAt(OffsetDateTime.now());
        return eventRepository.save(e);
    }

    private Show createShow(com.ticketrush.event.Event event, Venue venue) {
        Show s = new Show();
        s.setEvent(event);
        s.setVenue(venue);
        s.setStartsAt(OffsetDateTime.now().plusHours(2));
        s.setSaleOpensAt(OffsetDateTime.now().minusHours(1));
        s.setSaleClosesAt(OffsetDateTime.now().plusHours(4));
        s.setStatus(ShowStatus.SCHEDULED);
        return showRepository.save(s);
    }

    private SeatTier createTier(Show show, String name, Long priceCents) {
        SeatTier t = new SeatTier();
        t.setShow(show);
        t.setName(name);
        t.setPriceCents(priceCents);
        t.setCurrency("USD");
        return seatTierRepository.save(t);
    }

    private List<Seat> createSeats(Show show, SeatTier tier, int count) {
        List<Seat> seats = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            Seat s = new Seat();
            s.setShow(show);
            s.setTier(tier);
            s.setRowLabel("A");
            s.setSeatNumber(i);
            s.setStatus(SeatStatus.AVAILABLE);
            seats.add(s);
        }
        return seatRepository.saveAll(seats);
    }
}
