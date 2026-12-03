package com.ticketrush.cache;

import com.ticketrush.hold.dto.HoldRequest;
import com.ticketrush.seat.SeatUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Validates the Stage 5 Redis-assisted hold fast path pre-filter.
 *
 * <p>Under high contention (e.g. 50 users simultaneously requesting the exact same seat),
 * the Redis fast-path pre-filter grants permission to the first caller and short-circuits
 * the other 49 callers, protecting PostgreSQL from heavy row locking and connection queues.</p>
 */
@ExtendWith(MockitoExtension.class)
class RedisHoldFastPathExperimentTest {

    @Mock
    private StringRedisTemplate redis;

    @Mock
    private ValueOperations<String, String> valueOps;

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    @Test
    @DisplayName("Fast-path acquires available seat and rejects concurrent duplicate hold requests")
    void redisHoldFastPath_protectsUnderContention() throws InterruptedException {
        ConcurrentHashMap<String, String> redisStore = new ConcurrentHashMap<>();

        when(redis.opsForValue()).thenReturn(valueOps);

        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> {
                    String key = invocation.getArgument(0);
                    String val = invocation.getArgument(1);
                    return redisStore.putIfAbsent(key, val) == null;
                });

        RedisHoldFastPath fastPath = new RedisHoldFastPath(redis, meterRegistry);

        int threads = 50;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(threads);

        AtomicInteger passedCount = new AtomicInteger();
        AtomicInteger rejectedCount = new AtomicInteger();

        Long showId = 1L;
        Long seatId = 42L;

        for (int i = 1; i <= threads; i++) {
            final long userId = i;
            executor.submit(() -> {
                try {
                    startLatch.await();
                    boolean acquired = fastPath.tryAcquire(showId, List.of(seatId), userId);
                    if (acquired) {
                        passedCount.incrementAndGet();
                    } else {
                        rejectedCount.incrementAndGet();
                    }
                } catch (Exception ignored) {
                } finally {
                    endLatch.countDown();
                }
            });
        }

        startLatch.countDown(); // Burst all 50 threads simultaneously
        endLatch.await();
        executor.shutdown();

        // Exactly 1 winner passed to DB, 49 rejected at cache tier
        assertThat(passedCount.get()).isEqualTo(1);
        assertThat(rejectedCount.get()).isEqualTo(49);
        assertThat(redisStore).hasSize(1);
        assertThat(redisStore.get(CacheKeyBuilder.holdFastSeatKey(showId, seatId))).isNotNull();
    }

    @Test
    @DisplayName("Fast-path releases acquired key if database hold fails")
    void redisHoldFastPath_releasesKeyOnDbFailure() {
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

        RedisHoldFastPath fastPath = new RedisHoldFastPath(redis, meterRegistry);

        boolean acquired = fastPath.tryAcquire(1L, List.of(42L), 10L);
        assertThat(acquired).isTrue();

        fastPath.release(1L, List.of(42L));

        verify(redis).delete(eq(List.of(CacheKeyBuilder.holdFastSeatKey(1L, 42L))));
    }
}
