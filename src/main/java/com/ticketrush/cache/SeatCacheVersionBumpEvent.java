package com.ticketrush.cache;

/**
 * Domain event published when seat states are modified and recorded in the outbox.
 * Fired within the transaction so that cache version bumping happens AFTER_COMMIT.
 *
 * @param showId        the show whose seat states were updated
 * @param outboxEventId monotonic outbox sequence ID used as the cache version
 */
public record SeatCacheVersionBumpEvent(Long showId, Long outboxEventId) {
}
