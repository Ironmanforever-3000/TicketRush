package com.ticketrush.cache;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Redis-assisted hold fast-path pre-filter.
 *
 * <p>Acts as an optional fast-path rejection filter to prevent high-contention
 * database connection queues when many concurrent users vie for the same scarce seats.</p>
 *
 * <p><b>CRITICAL ARCHITECTURAL GUARANTEE:</b> This pre-filter NEVER authorizes a hold
 * by itself. The authoritative seat reservation ALWAYS proceeds through the ACID
 * atomic database UPDATE in PostgreSQL.</p>
 */
@Component
public class RedisHoldFastPath {

    private static final Logger log = LoggerFactory.getLogger(RedisHoldFastPath.class);
    private static final Duration HOLD_TTL = Duration.ofMinutes(5);

    private final StringRedisTemplate redis;
    private final MeterRegistry registry;

    public RedisHoldFastPath(StringRedisTemplate redis, MeterRegistry registry) {
        this.redis = redis;
        this.registry = registry;
    }

    /**
     * Attempts to acquire fast-path hold reservations in Redis for all requested seats.
     *
     * @param showId  the show ID
     * @param seatIds list of seats to hold
     * @param userId  requesting user ID
     * @return {@code true} if all seats were available in Redis; {@code false} if any seat is already held
     */
    public boolean tryAcquire(Long showId, List<Long> seatIds, Long userId) {
        List<String> acquiredKeys = new ArrayList<>();

        for (Long seatId : seatIds) {
            String key = CacheKeyBuilder.holdFastSeatKey(showId, seatId);
            try {
                Boolean set = redis.opsForValue().setIfAbsent(key, userId.toString(), HOLD_TTL);
                if (Boolean.TRUE.equals(set)) {
                    acquiredKeys.add(key);
                } else {
                    // Contention detected! Roll back keys acquired so far in this attempt
                    registry.counter("ticketrush.holds.redis.rejected").increment();
                    releaseKeys(acquiredKeys);
                    return false;
                }
            } catch (Exception e) {
                log.warn("Redis hold fast-path check failed for seatId={}, falling through to DB", seatId, e);
                // On Redis error, fail open to DB so user is not blocked
                releaseKeys(acquiredKeys);
                return true;
            }
        }

        registry.counter("ticketrush.holds.redis.passed").increment();
        return true;
    }

    /**
     * Releases fast-path locks for the specified seats (e.g. if DB transaction rolls back).
     */
    public void release(Long showId, List<Long> seatIds) {
        List<String> keys = seatIds.stream()
                .map(seatId -> CacheKeyBuilder.holdFastSeatKey(showId, seatId))
                .toList();
        releaseKeys(keys);
    }

    private void releaseKeys(List<String> keys) {
        if (keys.isEmpty()) return;
        try {
            redis.delete(keys);
        } catch (Exception e) {
            log.warn("Failed to release Redis hold keys: {}", keys, e);
        }
    }
}
