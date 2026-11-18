package com.ticketrush.concurrency;

import com.ticketrush.AbstractIntegrationTest;
import com.ticketrush.auth.Role;
import com.ticketrush.booking.BookingCreationResult;
import com.ticketrush.booking.BookingRequest;
import com.ticketrush.booking.BookingResponse;
import com.ticketrush.booking.BookingService;
import com.ticketrush.event.Event;
import com.ticketrush.event.EventStatus;
import com.ticketrush.hold.*;
import com.ticketrush.hold.dto.HoldRequest;
import com.ticketrush.hold.dto.HoldResponse;
import com.ticketrush.seat.Seat;
import com.ticketrush.seat.SeatStatus;
import com.ticketrush.seat.SeatTier;
import com.ticketrush.seat.SeatUnavailableException;
import com.ticketrush.show.Show;
import com.ticketrush.show.ShowStatus;
import com.ticketrush.user.User;
import com.ticketrush.venue.Venue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class Stage2ConcurrencyVerificationTest extends AbstractIntegrationTest {

    @Autowired private HoldService holdService;
    @Autowired private BookingService bookingService;
    @Autowired private HoldExpiryJob holdExpiryJob;

    private record TestSetup(Show show, SeatTier tier, List<Seat> seats, TestUser organizer) {}

    private TestSetup createShowWithSeats(int seatCount) {
        TestUser organizer = createUser(Role.ORGANIZER);

        Venue venue = new Venue();
        venue.setName("Concurrency Arena " + UUID.randomUUID());
        venue.setCity("Test City");
        venue.setLayoutJson("{}");
        venue.setCreatedAt(OffsetDateTime.now());
        venue = venueRepository.save(venue);

        Event event = new Event();
        event.setTitle("Concurrency Event " + UUID.randomUUID());
        event.setDescription("Testing race conditions");
        event.setCategory("CONCURRENCY");
        event.setStatus(EventStatus.PUBLISHED);
        event.setOrganizer(userRepository.findById(organizer.id()).orElseThrow());
        event.setCreatedAt(OffsetDateTime.now());
        event = eventRepository.save(event);

        Show show = new Show();
        show.setEvent(event);
        show.setVenue(venue);
        show.setStartsAt(OffsetDateTime.now().plusDays(2));
        show.setSaleOpensAt(OffsetDateTime.now().minusHours(1));
        show.setSaleClosesAt(OffsetDateTime.now().plusDays(1));
        show.setStatus(ShowStatus.SCHEDULED);
        show = showRepository.save(show);

        SeatTier tier = new SeatTier();
        tier.setShow(show);
        tier.setName("STANDARD");
        tier.setPriceCents(5000L);
        tier.setCurrency("USD");
        tier = seatTierRepository.save(tier);

        List<Seat> seats = new ArrayList<>();
        for (int i = 1; i <= seatCount; i++) {
            Seat seat = new Seat();
            seat.setShow(show);
            seat.setTier(tier);
            seat.setRowLabel("A");
            seat.setSeatNumber(i);
            seat.setStatus(SeatStatus.AVAILABLE);
            seats.add(seat);
        }
        seats = seatRepository.saveAll(seats);

        return new TestSetup(show, tier, seats, organizer);
    }

    @Test
    @DisplayName("1. Oversell Regression: 200 concurrent threads fight for 1 seat -> exactly 1 succeeds, 199 rejected")
    void oversellRegression_200ThreadsSingleSeat_exactlyOneSucceeds() throws Exception {
        TestSetup setup = createShowWithSeats(1);
        Long seatId = setup.seats.get(0).getId();
        Long showId = setup.show.getId();

        int concurrency = 200;
        List<TestUser> users = new ArrayList<>(concurrency);
        for (int i = 0; i < concurrency; i++) {
            users.add(createUser(Role.CUSTOMER));
        }

        ExecutorService executor = Executors.newFixedThreadPool(50);
        CountDownLatch readyLatch = new CountDownLatch(concurrency);
        CountDownLatch startLatch = new CountDownLatch(1);

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger rejectedCount = new AtomicInteger(0);
        AtomicInteger errorCount = new AtomicInteger(0);
        List<HoldResponse> successfulHolds = new CopyOnWriteArrayList<>();

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < concurrency; i++) {
            final TestUser user = users.get(i);
            futures.add(executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    HoldResponse resp = holdService.createHold(showId, new HoldRequest(user.id(), List.of(seatId)));
                    successCount.incrementAndGet();
                    successfulHolds.add(resp);
                } catch (SeatUnavailableException e) {
                    rejectedCount.incrementAndGet();
                } catch (Exception e) {
                    errorCount.incrementAndGet();
                }
            }));
        }

        readyLatch.await(10, TimeUnit.SECONDS);
        startLatch.countDown(); // Fire all 200 simultaneously

        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        executor.shutdown();

        // INVARIANT 1: Exactly 1 success, exactly 199 seat-unavailable rejections
        assertThat(successCount.get()).isEqualTo(1);
        assertThat(rejectedCount.get()).isEqualTo(199);
        assertThat(errorCount.get()).isZero();

        // INVARIANT 2: Database state verifies the winner and no corrupt duplicate holds
        Seat seatInDb = seatRepository.findById(seatId).orElseThrow();
        assertThat(seatInDb.getStatus()).isEqualTo(SeatStatus.HELD);
        assertThat(seatInDb.getHeldBy()).isEqualTo(successfulHolds.get(0).userId());

        List<Hold> activeHolds = holdRepository.findAll().stream()
                .filter(h -> h.getShow().getId().equals(showId) && h.getStatus() == HoldStatus.ACTIVE)
                .toList();
        assertThat(activeHolds).hasSize(1);
        assertThat(activeHolds.get(0).getSeatIds()).containsExactly(seatId);
    }

    @Test
    @DisplayName("2. Deadlock Prevention: Reversed seat locking order [A,B] vs [B,A] resolves with 0 deadlocks")
    void deadlockPrevention_reversedSeatIdOrder_noDeadlock() throws Exception {
        TestSetup setup = createShowWithSeats(10);
        Long showId = setup.show.getId();

        ExecutorService executor = Executors.newFixedThreadPool(20);

        // Run 20 concurrent pairings where thread 1 locks [idA, idB] and thread 2 locks [idB, idA]
        for (int pair = 0; pair < 5; pair++) {
            Long seatA = setup.seats.get(pair * 2).getId();
            Long seatB = setup.seats.get(pair * 2 + 1).getId();

            TestUser user1 = createUser(Role.CUSTOMER);
            TestUser user2 = createUser(Role.CUSTOMER);

            CountDownLatch start = new CountDownLatch(1);

            Future<?> f1 = executor.submit(() -> {
                try {
                    start.await();
                    holdService.createHold(showId, new HoldRequest(user1.id(), List.of(seatA, seatB)));
                } catch (SeatUnavailableException ignored) {
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            Future<?> f2 = executor.submit(() -> {
                try {
                    start.await();
                    // Inverted order passed from client
                    holdService.createHold(showId, new HoldRequest(user2.id(), List.of(seatB, seatA)));
                } catch (SeatUnavailableException ignored) {
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            start.countDown();
            // Both must finish without deadlock / SQL error 40P01
            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
        }

        executor.shutdown();
    }

    @Test
    @DisplayName("3. Multi-Seat All-or-Nothing: Partial availability results in atomic rollback (0 seats held)")
    void multiSeatAllOrNothing_oneSeatUnavailable_noneHeld() {
        TestSetup setup = createShowWithSeats(2);
        Seat seat1 = setup.seats.get(0);
        Seat seat2 = setup.seats.get(1);

        // Mark seat 2 as SOLD
        seat2.setStatus(SeatStatus.SOLD);
        seatRepository.save(seat2);

        TestUser customer = createUser(Role.CUSTOMER);

        // Attempt to hold both seat 1 (AVAILABLE) and seat 2 (SOLD)
        assertThatThrownBy(() -> holdService.createHold(setup.show.getId(),
                new HoldRequest(customer.id(), List.of(seat1.getId(), seat2.getId()))))
                .isInstanceOf(SeatUnavailableException.class);

        // Verification: Seat 1 MUST remain AVAILABLE (atomic all-or-nothing, no partial hold)
        Seat refreshedSeat1 = seatRepository.findById(seat1.getId()).orElseThrow();
        assertThat(refreshedSeat1.getStatus()).isEqualTo(SeatStatus.AVAILABLE);
        assertThat(refreshedSeat1.getHeldBy()).isNull();

        // No active holds created
        assertThat(holdRepository.findAll().stream()
                .filter(h -> h.getShow().getId().equals(setup.show.getId()) && h.getStatus() == HoldStatus.ACTIVE)
                .toList()).isEmpty();
    }

    @Test
    @DisplayName("4. Idempotency Under Concurrency: 10 concurrent requests with identical Idempotency-Key create exactly 1 booking")
    void idempotentBooking_concurrentSameKey_exactlyOneBookingCreated() throws Exception {
        TestSetup setup = createShowWithSeats(2);
        Long showId = setup.show.getId();
        List<Long> seatIds = List.of(setup.seats.get(0).getId(), setup.seats.get(1).getId());

        TestUser customer = createUser(Role.CUSTOMER);

        // Create hold
        HoldResponse hold = holdService.createHold(showId, new HoldRequest(customer.id(), seatIds));

        UUID idempotencyKey = UUID.randomUUID();
        BookingRequest bookingReq = new BookingRequest(showId, seatIds);

        int concurrency = 10;
        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);

        List<Future<BookingCreationResult>> futures = new ArrayList<>();
        for (int i = 0; i < concurrency; i++) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await();
                return bookingService.createBooking(customer.id(), idempotencyKey, bookingReq);
            }));
        }

        ready.await(5, TimeUnit.SECONDS);
        start.countDown();

        List<BookingCreationResult> results = new ArrayList<>();
        for (Future<BookingCreationResult> f : futures) {
            results.add(f.get(10, TimeUnit.SECONDS));
        }
        executor.shutdown();

        // Invariant 1: Exactly 1 result had created=true, 9 had created=false (idempotent replay)
        long createdCount = results.stream().filter(BookingCreationResult::created).count();
        assertThat(createdCount).isEqualTo(1);

        // Invariant 2: All 10 returned identical booking IDs
        Long canonicalBookingId = results.get(0).response().bookingId();
        assertThat(results).allSatisfy(r -> assertThat(r.response().bookingId()).isEqualTo(canonicalBookingId));

        // Invariant 3: DB contains exactly 1 booking row for this idempotency key
        var bookings = bookingRepository.findAll();
        long matches = bookings.stream().filter(b -> idempotencyKey.equals(b.getIdempotencyKey())).count();
        assertThat(matches).isEqualTo(1);

        // Invariant 4: Both seats are SOLD
        for (Long sId : seatIds) {
            Seat s = seatRepository.findById(sId).orElseThrow();
            assertThat(s.getStatus()).isEqualTo(SeatStatus.SOLD);
        }
    }

    @Test
    @DisplayName("5. Hold Expiry Sweeper: Expired HELD seat reverts to AVAILABLE and hold marked EXPIRED")
    void holdExpirySweeper_expiredHeldSeat_revertsToAvailable() {
        TestSetup setup = createShowWithSeats(1);
        Seat seat = setup.seats.get(0);
        TestUser customer = createUser(Role.CUSTOMER);

        HoldResponse holdResp = holdService.createHold(setup.show.getId(), new HoldRequest(customer.id(), List.of(seat.getId())));

        // Fast-forward hold expiry into the past
        OffsetDateTime past = OffsetDateTime.now().minusMinutes(10);
        jdbc.update("UPDATE seats SET hold_expires_at = ? WHERE id = ?", past, seat.getId());
        jdbc.update("UPDATE holds SET expires_at = ? WHERE id = ?", past, holdResp.holdId());

        // Run the expiry sweeper job
        holdExpiryJob.expireHolds();

        // Verify Seat reverted to AVAILABLE
        Seat refreshedSeat = seatRepository.findById(seat.getId()).orElseThrow();
        assertThat(refreshedSeat.getStatus()).isEqualTo(SeatStatus.AVAILABLE);
        assertThat(refreshedSeat.getHeldBy()).isNull();
        assertThat(refreshedSeat.getHoldExpiresAt()).isNull();

        // Verify Hold marked EXPIRED
        Hold refreshedHold = holdRepository.findById(holdResp.holdId()).orElseThrow();
        assertThat(refreshedHold.getStatus()).isEqualTo(HoldStatus.EXPIRED);
    }
}
