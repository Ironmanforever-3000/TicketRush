-- Phase 7 Stage 6: Database Optimization and Indexing
-- Targeted composite and partial indexes for high-throughput queries

-- 1. Index for show seat availability checks and filtering:
--    SELECT * FROM seats WHERE show_id = ? AND status = ?
CREATE INDEX IF NOT EXISTS idx_seats_show_status
    ON seats(show_id, status);

-- 2. Index for show seat tier lookups and price filtering:
--    SELECT * FROM seats WHERE show_id = ? AND tier_id = ?
CREATE INDEX IF NOT EXISTS idx_seats_show_tier
    ON seats(show_id, tier_id);

-- 3. Composite index for events listing with status filter:
--    SELECT * FROM events WHERE status = ? ORDER BY created_at DESC
CREATE INDEX IF NOT EXISTS idx_events_status_created
    ON events(status, created_at DESC);

-- 4. Index for outbox cleanup / pruning of published events:
CREATE INDEX IF NOT EXISTS idx_outbox_published
    ON outbox(published_at)
    WHERE published_at IS NOT NULL;
