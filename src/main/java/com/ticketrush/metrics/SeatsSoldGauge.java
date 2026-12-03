package com.ticketrush.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Exports durable count of confirmed sold seats read directly from PostgreSQL
 * ({@code booking_seats} joined to {@code CONFIRMED} bookings), so restarts never reset counts.
 */
@Component
@Profile("!worker & !migrate")
public class SeatsSoldGauge {

    private static final Logger log = LoggerFactory.getLogger(SeatsSoldGauge.class);
    private static final String SQL =
            "SELECT COUNT(*) FROM booking_seats bs JOIN bookings b ON bs.booking_id = b.id WHERE b.status = 'CONFIRMED'";

    private final AtomicLong soldSeats = new AtomicLong(0);
    private final JdbcTemplate jdbc;

    public SeatsSoldGauge(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        Gauge.builder("ticketrush.booking.seats_sold", soldSeats, AtomicLong::get)
                .description("Durable count of confirmed seats sold from PostgreSQL")
                .register(registry);
        updateCount();
    }

    @Scheduled(fixedDelay = 10_000)
    public void refresh() {
        updateCount();
    }

    private void updateCount() {
        try {
            Long count = jdbc.queryForObject(SQL, Long.class);
            if (count != null) {
                soldSeats.set(count);
            }
        } catch (Exception ex) {
            log.warn("Failed refreshing durable ticketrush.booking.seats_sold gauge: {}", ex.getMessage());
        }
    }
}
