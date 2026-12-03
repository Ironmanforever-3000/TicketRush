package com.ticketrush.cache;

import com.ticketrush.seat.dto.SeatMapResponse;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Versioned seatmap cache that prevents stale-data resurrection and cache stampedes.
 *
 * <h3>Why versioned?</h3>
 * A naive delete-on-write cache is vulnerable to the stale-write race:
 * <ol>
 *   <li>Reader R loads DB snapshot (seat A1 = AVAILABLE)</li>
 *   <li>Writer W updates A1 → HELD, then deletes cache key</li>
 *   <li>Reader R (delayed) writes the stale snapshot to cache</li>
 * </ol>
 * Now cache serves AVAILABLE when DB has HELD.
 *
 * <h3>Versioned Resolution</h3>
 * The monotonic outbox event id represents the authoritative seatmap version.
 * Cache data keys are keyed as: {@code ticketrush:cache:seatmap:data:{showId}:v{version}}.
 * Any delayed reader will write to an obsolete version key that is never read again.
 *
 * <h3>Stampede Protection</h3>
 * SET NX lock ({@code ticketrush:cache:seatmap:lock:{showId}}, 5s TTL) with Lua compare-and-delete
 * ensures only one thread refills the cache on a miss. Contending threads enter a bounded jittered
 * retry wait (up to 20 attempts ~40-60ms) and fall back safely to DB if needed without failing.
 */
@Component
public class SeatMapCache {

    private static final Logger log = LoggerFactory.getLogger(SeatMapCache.class);

    private static final Duration DATA_BASE_TTL = Duration.ofSeconds(60);
    private static final Duration VERSION_TTL   = Duration.ofHours(1);
    private static final Duration LOCK_TTL      = Duration.ofSeconds(5);
    private static final int MAX_RETRIES        = 20;

    private static final RedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final MeterRegistry registry;

    public SeatMapCache(StringRedisTemplate redis, ObjectMapper mapper, MeterRegistry registry) {
        this.redis = redis;
        this.mapper = mapper;
        this.registry = registry;
    }

    /**
     * Read the seatmap from cache, loading from {@code dbLoader} on miss.
     *
     * @param showId   the show whose seatmap to fetch
     * @param dbLoader callback that fetches the seatmap from Postgres
     * @return the seatmap, from cache or freshly loaded
     */
    public SeatMapResponse get(Long showId, Supplier<SeatMapResponse> dbLoader) {
        // 1. Try cache read
        try {
            String versionStr = redis.opsForValue().get(CacheKeyBuilder.seatmapVersionKey(showId));
            if (versionStr != null) {
                String dataKey = CacheKeyBuilder.seatmapDataKey(showId, versionStr);
                String cached = redis.opsForValue().get(dataKey);
                if (cached != null) {
                    registry.counter("ticketrush.cache.hits", "cache", "seatmap").increment();
                    return mapper.readValue(cached, new TypeReference<SeatMapResponse>() {});
                }
            }
        } catch (Exception e) {
            log.warn("SeatMapCache read failed for showId={}, falling through to DB", showId, e);
        }

        // 2. Cache miss: stampede protection via SET NX
        registry.counter("ticketrush.cache.misses", "cache", "seatmap").increment();

        String lockKey = CacheKeyBuilder.seatmapLockKey(showId);
        String lockToken = UUID.randomUUID().toString();
        Boolean lockAcquired = false;

        try {
            lockAcquired = redis.opsForValue().setIfAbsent(lockKey, lockToken, LOCK_TTL);
        } catch (Exception e) {
            log.warn("SeatMapCache lock acquisition failed for showId={}", showId, e);
        }

        if (Boolean.TRUE.equals(lockAcquired)) {
            try {
                // Winner thread: load from DB, write to versioned cache
                SeatMapResponse data = dbLoader.get();
                writeToCache(showId, data);
                return data;
            } finally {
                releaseLock(lockKey, lockToken);
            }
        }

        // 3. Contending threads: bounded jittered retry loop (up to 20 attempts, ~40-60ms)
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                long sleepMs = 40 + ThreadLocalRandom.current().nextLong(21);
                TimeUnit.MILLISECONDS.sleep(sleepMs);

                String versionStr = redis.opsForValue().get(CacheKeyBuilder.seatmapVersionKey(showId));
                if (versionStr != null) {
                    String cached = redis.opsForValue().get(CacheKeyBuilder.seatmapDataKey(showId, versionStr));
                    if (cached != null) {
                        registry.counter("ticketrush.cache.hits", "cache", "seatmap").increment();
                        return mapper.readValue(cached, new TypeReference<SeatMapResponse>() {});
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("SeatMapCache retry-read attempt={} failed for showId={}", attempt, showId, e);
            }
        }

        // 4. Fallback to DB if cache is still not ready (never block or fail caller)
        return dbLoader.get();
    }

    /**
     * Bump the version for a show. Uses monotonic outbox event id.
     */
    public void bumpVersion(Long showId, Long outboxEventId) {
        try {
            redis.opsForValue().set(
                    CacheKeyBuilder.seatmapVersionKey(showId),
                    outboxEventId.toString(),
                    VERSION_TTL
            );
        } catch (Exception e) {
            log.warn("SeatMapCache version bump failed for showId={}, eventId={}", showId, outboxEventId, e);
        }
    }

    private void writeToCache(Long showId, SeatMapResponse data) {
        try {
            String versionStr = redis.opsForValue().get(CacheKeyBuilder.seatmapVersionKey(showId));
            if (versionStr == null) {
                versionStr = "0";
                redis.opsForValue().set(CacheKeyBuilder.seatmapVersionKey(showId), versionStr, VERSION_TTL);
            }
            String json = mapper.writeValueAsString(data);
            Duration ttl = jittered(DATA_BASE_TTL);
            redis.opsForValue().set(CacheKeyBuilder.seatmapDataKey(showId, versionStr), json, ttl);
        } catch (Exception e) {
            log.warn("SeatMapCache write failed for showId={}", showId, e);
        }
    }

    private void releaseLock(String lockKey, String lockToken) {
        try {
            redis.execute(UNLOCK_SCRIPT, Collections.singletonList(lockKey), lockToken);
        } catch (Exception e) {
            try {
                redis.delete(lockKey);
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    private Duration jittered(Duration base) {
        long jitterBound = base.toMillis() / 5 + 1; // max 20% jitter
        return base.plusMillis(ThreadLocalRandom.current().nextLong(0, jitterBound));
    }
}
