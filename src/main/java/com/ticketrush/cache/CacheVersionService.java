package com.ticketrush.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;

/**
 * Listens for {@link SeatCacheVersionBumpEvent} after the database transaction commits,
 * updating the version key in Redis.
 *
 * <p>Key format: {@code ticketrush:cache:seatmap:version:{showId}}</p>
 */
@Service
public class CacheVersionService {

    private static final Logger log = LoggerFactory.getLogger(CacheVersionService.class);
    private static final Duration VERSION_TTL = Duration.ofHours(1);

    private final StringRedisTemplate redis;

    public CacheVersionService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSeatStateCommitted(SeatCacheVersionBumpEvent event) {
        if (event == null || event.showId() == null || event.outboxEventId() == null) {
            return;
        }
        try {
            String key = CacheKeyBuilder.seatmapVersionKey(event.showId());
            redis.opsForValue().set(key, event.outboxEventId().toString(), VERSION_TTL);
            log.debug("Bumped seatmap cache version for showId={} to outboxId={}",
                    event.showId(), event.outboxEventId());
        } catch (Exception e) {
            log.warn("Failed to bump seatmap cache version for showId={}, outboxId={}",
                    event.showId(), event.outboxEventId(), e);
        }
    }
}
