package com.ticketrush.booking;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class BookingRepositoryImpl implements BookingRepositoryCustom {

    private final JdbcTemplate jdbcTemplate;
    private final boolean isPostgres;

    public BookingRepositoryImpl(JdbcTemplate jdbcTemplate, DataSource dataSource) {
        this.jdbcTemplate = jdbcTemplate;
        boolean postgres = true;
        if (dataSource != null) {
            try (var conn = dataSource.getConnection()) {
                postgres = "PostgreSQL".equalsIgnoreCase(conn.getMetaData().getDatabaseProductName());
            } catch (Exception ignored) {
            }
        }
        this.isPostgres = postgres;
    }

    @Override
    public Optional<Long> insertIfAbsent(
            Long userId,
            Long showId,
            Long holdId,
            Long totalCents,
            UUID idempotencyKey) {

        List<Long> existing = jdbcTemplate.query(
                "SELECT id FROM bookings WHERE user_id = ? AND idempotency_key = ?",
                (rs, rowNum) -> rs.getLong("id"),
                userId, idempotencyKey
        );

        if (!existing.isEmpty()) {
            return Optional.empty();
        }

        if (isPostgres) {
            List<Long> insertedIds = jdbcTemplate.query(
                    """
                    INSERT INTO bookings (
                        user_id, show_id, hold_id, total_cents, status, idempotency_key, created_at
                    )
                    VALUES (?, ?, ?, ?, 'PENDING', ?, CURRENT_TIMESTAMP)
                    ON CONFLICT (user_id, idempotency_key) DO NOTHING
                    RETURNING id
                    """,
                    (rs, rowNum) -> rs.getLong("id"),
                    userId, showId, holdId, totalCents, idempotencyKey
            );

            if (insertedIds.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(insertedIds.get(0));
        } else {
            try {
                KeyHolder keyHolder = new GeneratedKeyHolder();
                jdbcTemplate.update(connection -> {
                    PreparedStatement ps = connection.prepareStatement(
                            """
                            INSERT INTO bookings (
                                user_id, show_id, hold_id, total_cents, status, idempotency_key, created_at
                            )
                            VALUES (?, ?, ?, ?, 'PENDING', ?, CURRENT_TIMESTAMP)
                            """,
                            Statement.RETURN_GENERATED_KEYS
                    );
                    ps.setLong(1, userId);
                    ps.setLong(2, showId);
                    ps.setLong(3, holdId);
                    ps.setLong(4, totalCents);
                    ps.setObject(5, idempotencyKey);
                    return ps;
                }, keyHolder);

                if (keyHolder.getKey() != null) {
                    return Optional.of(keyHolder.getKey().longValue());
                }
            } catch (DuplicateKeyException duplicate) {
                return Optional.empty();
            }

            List<Long> afterInsert = jdbcTemplate.query(
                    "SELECT id FROM bookings WHERE user_id = ? AND idempotency_key = ?",
                    (rs, rowNum) -> rs.getLong("id"),
                    userId, idempotencyKey
            );
            return afterInsert.isEmpty() ? Optional.empty() : Optional.of(afterInsert.get(0));
        }
    }
}
