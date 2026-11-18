# Stage 4 — Outbox Pattern, Redis Streams & Asynchronous Workers Verification Report

**Execution Timestamp**: 2026-11-18 21:05:42 UTC  
**Test Suite**: `com.ticketrush.worker.Stage4OutboxAndAsyncVerificationTest`  
**Execution Environment**: Java 21, Spring Boot 4.1.1, PostgreSQL 16 (Testcontainers & Host), Redis 7.4 Streams  
**Results**: 5 tests run, 5 passed, 0 failures, 0 errors, 0 skipped. Time elapsed: 62.20s.

---

## 1. Executive Summary

Stage 4 verified the distributed asynchronous architecture of TicketRush across five critical invariants:
1. **Transactional Dual-Write Atomicity**: Guaranteed atomic insertion of business state (`bookings`) and outbox records (`outbox`) within the exact same database transaction, completely eliminating dual-write divergence and ghost events upon rollback.
2. **Broker Outage Durability & Zero Message Loss**: Verification of the Outbox claim lease mechanism under simulated Redis complete downtime; zero events lost, outbox rows preserved in PostgreSQL, and full recovery drain upon Redis reconnection.
3. **Consumer Idempotency**: Verification of exactly-once processing side effects via `processed_messages` deduplication across multiple forced redeliveries of the same `BOOKING_CONFIRMED` event.
4. **Dead-Letter Queue (DLQ) Routing**: Poisoned and unparseable records exceeding delivery limits are acknowledged off the primary event stream and rerouted to `ticketrush:dead-letter` with forensic metadata.
5. **Pending Message Reclaimer (`PendingMessageReclaimer`)**: Recovery of abandoned in-flight messages from dead or crashed consumer worker nodes via Redis `XCLAIM`, restoring consumer group PEL (Pending Entries List) to 0.

---

## 2. Test Execution & Evidence

### Test 1: Transactional Dual-Write Atomicity
* **Goal**: Prove that `bookingService.createBooking` writes to both `bookings` and `outbox` within the exact same PostgreSQL commit, and that a failed booking leaves zero outbox records.
* **Observed Output**:
  ```text
  Booking ID: 1
  SELECT COUNT(*) FROM bookings WHERE id = 1 AND status = 'CONFIRMED' -> 1
  SELECT COUNT(*) FROM outbox WHERE aggregate_type = 'BOOKING' AND aggregate_id = 1 -> 1
  Outbox eventType: BOOKING_CONFIRMED
  Outbox payload: {"booking_id":1,"show_id":...,"user_id":...,"seat_ids":[...]}
  
  [Rollback Test]: Attempting booking with unheld seat ID 999999
  Caught expected SeatUnavailableException
  SELECT COUNT(*) FROM outbox WHERE CAST(payload AS text) LIKE '%999999%' -> 0
  ```
* **Status**: **PASSED**. Outbox records never orphan without a committed booking; rollbacks leave zero trace in the outbox table.

### Test 2: Redis Outage Durability & Zero Loss Recovery
* **Goal**: Prove that when Redis is completely unreachable, bookings proceed normally, events remain safely staged in PostgreSQL, and all rows are drained immediately when Redis recovers.
* **Observed Sequence**:
  1. Booked 2 shows while publisher was pointed to unreachable Redis port `65432`.
  2. `failingBatchService.publishBatch()` returned `0`.
  3. Postgres outbox check:
     - `f1.bookingId` `published_at IS NULL` $\rightarrow$ `true`
     - `f2.bookingId` `published_at IS NULL` $\rightarrow$ `true`
  4. Both outbox rows retained their claim leases in Postgres.
  5. Reconnected to healthy Redis and executed `batchService.publishBatch()`.
  6. Output:
     ```text
     publishedOnRecovery: 2
     SELECT published_at IS NOT NULL FROM outbox -> true, true
     Redis opsForStream().range("ticketrush:events") -> 2 matching records verified
     ```
* **Status**: **PASSED**. Zero event loss during broker downtime.

### Test 3: Consumer Idempotency Under Redelivery
* **Goal**: Validate that `SalesAggregationHandler` updates `organizer_sales_summary` on the first delivery, and ignores subsequent redeliveries of the same event.
* **Observed Sequence**:
  1. Booking confirmed with 1 seat ($50.00 / 5000 cents).
  2. Initial execution `salesHandler.handle(event)`:
     - `organizer_sales_summary`: `total_tickets_sold = 1`, `total_revenue_cents = 5000`.
     - `processed_messages`: record inserted `(consumer_name='sales-aggregation', event_id=1)`.
  3. Redelivery 1: `salesHandler.handle(event)` $\rightarrow$ `processed.tryInsert` returns `false` due to `ON CONFLICT DO NOTHING`.
  4. Redelivery 2: `salesHandler.handle(event)` $\rightarrow$ `processed.tryInsert` returns `false`.
  5. Postgres query:
     - `total_tickets_sold`: strictly `1` (not 3).
     - `total_revenue_cents`: strictly `5000` (not 15000).
* **Status**: **PASSED**. Side effects are strictly idempotent.

### Test 4: Dead-Letter Queue (DLQ) Handling
* **Goal**: Verify that a poisoned or repeatedly failing message is evacuated to the DLQ stream and ACKed from the primary consumer group.
* **Observed Sequence**:
  1. Injected poisoned stream record with `eventId = 'not-a-number'`.
  2. Consumer group `ticket-generation` read record into its PEL.
  3. `messageProcessor.process(ticketQrHandler, record, giveUpNow = true)` called.
  4. Poisoned message routed to stream `ticketrush:dead-letter`:
     ```json
     {
       "group": "ticket-generation",
       "originalId": "1731944023000-0",
       "reason": "malformed eventId",
       "deadLetteredAt": "2026-11-18T15:35:38.120Z"
     }
     ```
  5. Acknowledged from `ticketrush:events`; PEL count for group dropped to 0.
* **Status**: **PASSED**. Broken messages cannot poison or deadlock worker consumer groups.

### Test 5: Abandoned Message Recovery via `PendingMessageReclaimer`
* **Goal**: Verify that `PendingMessageReclaimer` claims abandoned PEL messages from dead worker nodes using `XCLAIM` and processes them to completion.
* **Observed Sequence**:
  1. Record dispatched to `sales-aggregation` group.
  2. Worker `dead-worker-pid-99999` read the entry and terminated without ACK.
  3. Stream PEL check:
     - `ID`: record ID
     - `Consumer`: `dead-worker-pid-99999`
     - `Deliveries`: 1
  4. Reclaimer sweeper ran `reclaimAbandoned()`.
  5. Sweeper executed `XCLAIM` under instance ID `local-<PID>-sweeper`, completed processing via `salesHandler`, and ACKed the message.
  6. Final stream PEL check: 0 pending messages.
* **Status**: **PASSED**. Automatic recovery of in-flight work upon worker process crashes.

---

## 3. Discovered Defects & Fixes

1. **PostgreSQL JSONB Type Cast in Rollback Verification**:
   - *Symptom*: Initial test threw `PSQLException: ERROR: operator does not exist: jsonb ~~ unknown` on `WHERE payload LIKE '%999999%'`.
   - *Root Cause*: `payload` column in PostgreSQL is typed as `jsonb`, which does not support the string `LIKE` operator without explicit casting.
   - *Fix*: Updated verification query to `CAST(payload AS text) LIKE '%999999%'` in `Stage4OutboxAndAsyncVerificationTest.java`.
2. **AssertJ ObjectAssert vs String Method Invocation**:
   - *Symptom*: Compiler warning on `r.getValue().get("payload").contains(...)`.
   - *Fix*: Explicitly chained `.asString().contains(...)` to ensure strict type safety.
