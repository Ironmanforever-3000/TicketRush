package com.ticketrush.cache;

/**
 * Centralized Redis cache key builder enforcing the strict {@code ticketrush:cache:*} namespace.
 */
public final class CacheKeyBuilder {

    private CacheKeyBuilder() {}

    public static final String PREFIX = "ticketrush:cache:";

    // --- Events Cache Keys ---
    public static String eventIdKey(Long id) {
        return PREFIX + "events:id:" + id;
    }

    public static String eventNegativeKey(Long id) {
        return PREFIX + "events:negative:" + id;
    }

    public static String eventsListKey(String category, int page, int size) {
        String cat = (category != null && !category.isBlank()) ? category : "-";
        return PREFIX + "events:cat:" + cat + ":page:" + page + ":size:" + size;
    }

    // --- SeatMap Cache Keys ---
    public static String seatmapVersionKey(Long showId) {
        return PREFIX + "seatmap:version:" + showId;
    }

    public static String seatmapDataKey(Long showId, String version) {
        return PREFIX + "seatmap:data:" + showId + ":v" + version;
    }

    public static String seatmapLockKey(Long showId) {
        return PREFIX + "seatmap:lock:" + showId;
    }

    // --- Redis Hold Fast-Path Keys (Stage 5) ---
    public static String holdFastSeatKey(Long showId, Long seatId) {
        return PREFIX + "holdfast:show:" + showId + ":seat:" + seatId;
    }
}
