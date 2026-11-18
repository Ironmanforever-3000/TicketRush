package com.ticketrush.worker;

import com.ticketrush.booking.BookingRequest;
import com.ticketrush.seat.SeatUnavailableException;
import com.ticketrush.outbox.OutboxBatchService;
import com.ticketrush.outbox.OutboxClaimService;
import com.ticketrush.outbox.OutboxEvent;
import com.ticketrush.outbox.OutboxRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

public class Stage4OutboxAndAsyncVerificationTest extends AbstractWorkerIntegrationTest {

    @Autowired private OutboxBatchService batchService;
    @Autowired private OutboxClaimService claimService;
    @Autowired private OutboxRepository outboxRepo;
    @Autowired private ConsumerGroupInitializer groupInit;
    @Autowired private StreamMessageProcessor messageProcessor;
    @Autowired private PendingMessageReclaimer reclaimer;
    @Autowired private SalesAggregationHandler salesHandler;
    @Autowired private TicketQrHandler ticketQrHandler;
    @Autowired private DeadLetterPublisher deadLetterPublisher;
    @Autowired private ObjectMapper objectMapper;

    @Value("${app.events.dead-letter-stream:ticketrush:dead-letter}")
    private String deadLetterStream;

    private StringRedisTemplate createBrokenRedisTemplate() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory("127.0.0.1", 65432);
        factory.afterPropertiesSet();
        StringRedisTemplate template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        return template;
    }

    @Test
    @DisplayName("1. Transactional Dual-Write: Booking commit and Outbox event are written atomically in 1 DB tx")
    void transactionalDualWrite_bookingAndOutboxAreAtomic() {
        WorkerFixture f = bookedShow(2);
        Long bookingId = f.bookingId();

        // 1a. Verify booking exists in DB
        Integer bookingCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM bookings WHERE id = ? AND status = 'CONFIRMED'", Integer.class, bookingId);
        assertThat(bookingCount).isEqualTo(1);

        // 1b. Verify corresponding outbox row was written in same commit
        List<OutboxEvent> outboxRows = outboxRepo.findAll().stream()
                .filter(o -> "BOOKING".equals(o.getAggregateType()) && bookingId.equals(o.getAggregateId()))
                .toList();
        assertThat(outboxRows).hasSize(1);
        OutboxEvent event = outboxRows.get(0);
        assertThat(event.getEventType()).isEqualTo("BOOKING_CONFIRMED");
        assertThat(event.getPayload()).contains(bookingId.toString());

        // 1c. Rollback atomicity: Failure on invalid booking does NOT leak an outbox event
        HoldFixture hf = holdSeats(1);
        assertThatThrownBy(() -> bookingService.createBooking(
                hf.userId(), UUID.randomUUID(), new BookingRequest(hf.showId(), List.of(999999L))))
                .isInstanceOf(SeatUnavailableException.class);

        Integer leakedOutbox = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox WHERE CAST(payload AS text) LIKE '%999999%'", Integer.class);
        assertThat(leakedOutbox).isZero();
    }

    @Test
    @DisplayName("2. Redis Outage Durability: Outbox rows survive Redis downtime and publish on reconnect with 0 loss")
    void redisOutageDurability_zeroMessageLoss() {
        WorkerFixture f1 = bookedShow(1);
        WorkerFixture f2 = bookedShow(1);

        // 2a. Simulate broken Redis: publisher fails gracefully without losing outbox rows
        StringRedisTemplate brokenRedis = createBrokenRedisTemplate();
        OutboxBatchService failingBatchService = new OutboxBatchService(claimService, brokenRedis);
        ReflectionTestUtils.setField(failingBatchService, "stream", stream);
        ReflectionTestUtils.setField(failingBatchService, "batchSize", 100);
        ReflectionTestUtils.setField(failingBatchService, "leaseSeconds", 30);

        int publishedWhenDown = failingBatchService.publishBatch();
        assertThat(publishedWhenDown).isZero();

        // Verify both events remain in DB outbox table with published_at IS NULL
        Boolean f1Unpublished = jdbc.queryForObject(
                "SELECT published_at IS NULL FROM outbox WHERE aggregate_type = 'BOOKING' AND aggregate_id = ?",
                Boolean.class, f1.bookingId());
        Boolean f2Unpublished = jdbc.queryForObject(
                "SELECT published_at IS NULL FROM outbox WHERE aggregate_type = 'BOOKING' AND aggregate_id = ?",
                Boolean.class, f2.bookingId());
        assertThat(f1Unpublished).isTrue();
        assertThat(f2Unpublished).isTrue();

        // 2b. Reconnect: release expired claim lease and run production batchService
        jdbc.update("UPDATE outbox SET claimed_at = now() - interval '35 seconds' WHERE published_at IS NULL");
        int publishedOnRecovery = batchService.publishBatch();
        assertThat(publishedOnRecovery).isGreaterThanOrEqualTo(2);

        // Verify outbox rows are now marked published
        Boolean f1Published = jdbc.queryForObject(
                "SELECT published_at IS NOT NULL FROM outbox WHERE aggregate_type = 'BOOKING' AND aggregate_id = ?",
                Boolean.class, f1.bookingId());
        Boolean f2Published = jdbc.queryForObject(
                "SELECT published_at IS NOT NULL FROM outbox WHERE aggregate_type = 'BOOKING' AND aggregate_id = ?",
                Boolean.class, f2.bookingId());
        assertThat(f1Published).isTrue();
        assertThat(f2Published).isTrue();

        // Verify events exist in Redis stream
        var streamRecords = redis.opsForStream().range(stream, Range.unbounded());
        assertThat(streamRecords).anySatisfy(r ->
                assertThat(r.getValue().get("payload")).asString().contains(f1.bookingId().toString()));
        assertThat(streamRecords).anySatisfy(r ->
                assertThat(r.getValue().get("payload")).asString().contains(f2.bookingId().toString()));
    }

    @Test
    @DisplayName("3. Consumer Idempotency: Multiple redeliveries of same event do not double-process or double-count")
    void consumerIdempotency_noDuplicateAggregation() throws Exception {
        WorkerFixture f = bookedShow(1);
        StreamEvent event = confirmedEventFor(f);
        Long organizerId = f.organizerId();

        // Reset or clear existing sales record for clean check
        jdbc.update("DELETE FROM organizer_sales_summary WHERE organizer_id = ?", organizerId);
        jdbc.update("DELETE FROM processed_messages WHERE consumer_name = 'sales-aggregation' AND event_id = ?",
                Long.parseLong(event.eventId()));

        // First delivery
        salesHandler.handle(event);

        Long ticketsSold = jdbc.queryForObject(
                "SELECT total_tickets_sold FROM organizer_sales_summary WHERE organizer_id = ?", Long.class, organizerId);
        Long revenueCents = jdbc.queryForObject(
                "SELECT total_revenue_cents FROM organizer_sales_summary WHERE organizer_id = ?", Long.class, organizerId);
        assertThat(ticketsSold).isEqualTo(1L);
        assertThat(revenueCents).isEqualTo(5000L);

        // Second delivery (redelivery due to network timeout or retry)
        salesHandler.handle(event);

        // Third delivery
        salesHandler.handle(event);

        // Assert strictly unchanged
        Long ticketsSoldAfterRetries = jdbc.queryForObject(
                "SELECT total_tickets_sold FROM organizer_sales_summary WHERE organizer_id = ?", Long.class, organizerId);
        Long revenueAfterRetries = jdbc.queryForObject(
                "SELECT total_revenue_cents FROM organizer_sales_summary WHERE organizer_id = ?", Long.class, organizerId);
        assertThat(ticketsSoldAfterRetries).isEqualTo(1L);
        assertThat(revenueAfterRetries).isEqualTo(5000L);
    }

    @Test
    @DisplayName("4. Dead-Letter Handling: Failed message exceeding max deliveries routed to DLQ & acked from stream")
    void deadLetter_routedToDlqAndAcked() {
        String testGroup = "ticket-generation";
        groupInit.ensureGroup(testGroup);

        // Publish a poisoned record with malformed eventId that cannot be parsed
        String poisonedRecordId = redis.opsForStream().add(StreamRecords.newRecord().in(stream).ofMap(Map.of(
                "eventId", "not-a-number",
                "eventType", "BOOKING_CONFIRMED",
                "payload", "{}",
                "occurredAt", Instant.now().toString()))).getValue();

        // Read the poisoned record in consumer group so it enters PEL
        List<MapRecord<String, String, String>> records = redis.<String, String>opsForStream().read(
                Consumer.from(testGroup, "test-consumer-dlq"),
                StreamOffset.create(stream, ReadOffset.lastConsumed()));

        assertThat(records).isNotEmpty();
        MapRecord<String, String, String> record = records.stream()
                .filter(r -> poisonedRecordId.equals(r.getId().getValue()))
                .findFirst().orElseThrow();

        // Process with giveUpNow = true (exceeded delivery limit)
        boolean resolved = messageProcessor.process(ticketQrHandler, record, true);
        assertThat(resolved).isTrue();

        // Verify message was moved to DLQ stream
        var dlqRecords = redis.opsForStream().range(deadLetterStream, Range.unbounded());
        assertThat(dlqRecords).anySatisfy(dlqRec -> {
            assertThat(dlqRec.getValue().get("group")).isEqualTo(testGroup);
            assertThat(dlqRec.getValue().get("originalId")).isEqualTo(poisonedRecordId);
            assertThat(dlqRec.getValue().get("reason")).asString().contains("malformed eventId");
        });

        // Verify message was acknowledged and removed from consumer group pending entries
        var pending = redis.opsForStream().pending(stream, testGroup, Range.unbounded(), 100);
        assertThat(pending).noneSatisfy(p -> assertThat(p.getIdAsString()).isEqualTo(poisonedRecordId));
    }

    @Test
    @DisplayName("5. Pending Message Reclaimer: Sweeper claims abandoned messages from crashed workers via XCLAIM")
    void pendingMessageReclaimer_claimsAndProcessesAbandonedMessages() {
        String testGroup = "sales-aggregation";
        groupInit.ensureGroup(testGroup);

        WorkerFixture f = bookedShow(1);
        StreamEvent event = confirmedEventFor(f);

        // Publish event to stream
        String recordId = redis.opsForStream().add(StreamRecords.newRecord().in(stream).ofMap(Map.of(
                "eventId", event.eventId(),
                "eventType", event.eventType(),
                "payload", event.payload(),
                "occurredAt", Instant.now().toString()))).getValue();

        // Dead worker reads message without ACKing (simulating crash)
        redis.<String, String>opsForStream().read(
                Consumer.from(testGroup, "dead-worker-pid-99999"),
                StreamOffset.create(stream, ReadOffset.lastConsumed()));

        // Verify message is in PEL for testGroup
        var initialPending = redis.opsForStream().pending(stream, testGroup, Range.unbounded(), 100);
        assertThat(initialPending).anySatisfy(p -> {
            assertThat(p.getIdAsString()).isEqualTo(recordId);
            assertThat(p.getConsumerName()).isEqualTo("dead-worker-pid-99999");
        });

        // Configure sweeper with 0s idle threshold to claim immediately
        ReflectionTestUtils.setField(reclaimer, "pendingIdleSeconds", 0L);

        // Run reclaimer sweeper
        reclaimer.reclaimAbandoned();

        // Verify pending entries list no longer contains the abandoned message
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            var updatedPending = redis.opsForStream().pending(stream, testGroup, Range.unbounded(), 100);
            assertThat(updatedPending).noneSatisfy(p -> assertThat(p.getIdAsString()).isEqualTo(recordId));
        });
    }
}
