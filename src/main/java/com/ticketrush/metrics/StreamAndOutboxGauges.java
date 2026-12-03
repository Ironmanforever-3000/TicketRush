package com.ticketrush.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Exports durable outbox unpublished depth (Postgres) and Redis Stream backlog / pending / DLQ gauges.
 */
@Component
@Profile("!worker & !migrate")
public class StreamAndOutboxGauges {

    private static final Logger log = LoggerFactory.getLogger(StreamAndOutboxGauges.class);

    private final AtomicLong unpublishedOutbox = new AtomicLong(0);
    private final AtomicLong streamLength = new AtomicLong(0);
    private final AtomicLong deadLetterLength = new AtomicLong(0);
    private final AtomicLong streamPending = new AtomicLong(0);

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final String streamKey;
    private final String deadLetterKey;

    public StreamAndOutboxGauges(
            JdbcTemplate jdbc,
            StringRedisTemplate redis,
            MeterRegistry registry,
            @Value("${app.events.stream:ticketrush:events}") String streamKey,
            @Value("${app.events.dead-letter-stream:ticketrush:dead-letter}") String deadLetterKey) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.streamKey = streamKey;
        this.deadLetterKey = deadLetterKey;

        Gauge.builder("ticketrush.outbox.unpublished", unpublishedOutbox, AtomicLong::get)
                .description("Unpublished rows currently queued in Postgres outbox")
                .register(registry);
        Gauge.builder("ticketrush.events.stream.length", streamLength, AtomicLong::get)
                .description("Total entries currently in the Redis events stream")
                .register(registry);
        Gauge.builder("ticketrush.events.dead_letter.length", deadLetterLength, AtomicLong::get)
                .description("Total entries currently in the Redis dead-letter stream")
                .register(registry);
        Gauge.builder("ticketrush.events.stream.pending", streamPending, AtomicLong::get)
                .description("Pending unacknowledged entries across worker consumer groups")
                .register(registry);
    }

    @Scheduled(fixedDelay = 15_000)
    public void refresh() {
        try {
            Long outboxCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM outbox WHERE published = false", Long.class);
            if (outboxCount != null) {
                unpublishedOutbox.set(outboxCount);
            }
        } catch (Exception ex) {
            log.debug("Outbox gauge refresh skipped: {}", ex.getMessage());
        }

        try {
            Long mainLen = redis.opsForStream().size(streamKey);
            streamLength.set(mainLen != null ? mainLen : 0);
            Long dlqLen = redis.opsForStream().size(deadLetterKey);
            deadLetterLength.set(dlqLen != null ? dlqLen : 0);

            long pendingTotal = 0;
            for (String group : new String[]{"ticket-generation", "email-notification", "sales-aggregation"}) {
                try {
                    PendingMessagesSummary summary = redis.opsForStream().pending(streamKey, group);
                    if (summary != null) {
                        pendingTotal += summary.getTotalPendingMessages();
                    }
                } catch (Exception ignored) {
                    // Group may not be initialized before worker starts
                }
            }
            streamPending.set(pendingTotal);
        } catch (Exception ex) {
            log.debug("Redis stream gauge refresh skipped (degraded mode): {}", ex.getMessage());
        }
    }
}
