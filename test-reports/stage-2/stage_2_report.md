# Stage 2 Verification Report — Concurrency & Booking Verification

## 1. Concurrency Invariants & Verification Results

### Test Suite: `Stage2ConcurrencyVerificationTest`
All 5 concurrency tests executed live and passed: **5 tests run, 0 failures, 0 errors, 0 skipped**.
Full suite verification: **138 tests run, 0 failures, 0 errors — `BUILD SUCCESS`**.

---

### Invariant 1: Oversell Regression (200 Concurrent Threads vs 1 Seat)
- **Scenario**: 200 concurrent worker threads initialized via `CountDownLatch` and fired simultaneously against a single `AVAILABLE` seat.
- **Observed Results**:
  - Successful holds: **exactly 1** (HTTP 201)
  - Rejected holds: **exactly 199** (`SeatUnavailableException` / HTTP 409 Conflict)
  - Unhandled errors / 5xx: **0**
- **Database Verification**:
  - `SELECT status, held_by FROM seats WHERE id = :seatId` $\rightarrow$ Status `HELD`, `held_by` matches winning user ID.
  - `SELECT COUNT(*) FROM holds WHERE show_id = :showId AND status = 'ACTIVE'` $\rightarrow$ **exactly 1**.
  - **Verdict**: PASS — Zero oversells under extreme contention.

---

### Invariant 2: Deadlock Prevention Under Inverted Lock Ordering
- **Scenario**: Concurrent threads attempting to lock identical seat pairs in opposite order:
  - Thread 1 locks `[SeatA, SeatB]` (e.g., `id1 < id2`)
  - Thread 2 locks `[SeatB, SeatA]` in reversed order (`id2, id1`)
  - Executed across 20 concurrent pairings.
- **Observed Results**:
  - Deadlocks detected (PostgreSQL `40P01` / Spring `CannotAcquireLockException`): **0**
  - All threads completed cleanly without timing out or blocking.
- **Mechanism**: `HoldServiceImpl` enforces deterministic seat ordering before database query execution:
  `request.seatIds().stream().distinct().sorted().toList()`, followed by `seatRepository.lockSeatsForUpdate(seatIds)` (`ORDER BY id FOR UPDATE`).
- **Verdict**: PASS.

---

### Invariant 3: Multi-Seat All-or-Nothing Atomicity
- **Scenario**: User requests a hold on two seats: Seat 1 (`AVAILABLE`) and Seat 2 (`SOLD`).
- **Observed Results**:
  - Threw `SeatUnavailableException` ("One or more seats are unavailable").
  - Database state check on Seat 1: remains `AVAILABLE`, `held_by` is `NULL`.
  - Active holds created: **0**.
- **Verdict**: PASS — Transactional atomicity guarantees zero partial holds.

---

### Invariant 4: Concurrent Booking Idempotency
- **Scenario**: 10 concurrent threads sending the exact same `Idempotency-Key` UUID for an active hold.
- **Observed Results**:
  - `created=true` (initial booking): **exactly 1**
  - `created=false` (idempotent replay): **exactly 9**
  - Booking ID uniformity: All 10 threads received the identical canonical `bookingId`.
  - Database records: **exactly 1 row** in `bookings` for the given idempotency key.
  - Seat state: Both seats transitioned to `SOLD`.
- **Verdict**: PASS.

---

### Invariant 5: Hold Expiry Background Sweeper
- **Scenario**: Seat placed in `HELD` status with `expires_at` shifted into the past. Sweeper `HoldExpiryJob.expireHolds()` executed.
- **Observed Results**:
  - Seat status reverted from `HELD` $\rightarrow$ `AVAILABLE`.
  - `held_by` and `hold_expires_at` cleared to `NULL`.
  - Hold record updated from `ACTIVE` $\rightarrow$ `EXPIRED`.
  - Outbox event emitted: `SEAT_STATE_CHANGED` with payload `AVAILABLE`.
- **Verdict**: PASS.

---

## 2. Defects Identified & Remediated

### Defect 1: In-Memory Lock Carrier Thread Pinning & Race Condition
* **Location**: `BookingServiceImpl.java`
* **Root Cause**: An in-memory `synchronized(lock)` block was used for idempotency deduplication. This suffered from two fatal flaws:
  1. Under Java 21 / Project Loom, `synchronized` pins virtual threads to carrier threads during database I/O.
  2. The `synchronized` block exited *before* Spring's transaction interceptor committed the transaction. A second thread acquired the lock while the first transaction was still in-flight, finding no committed booking and crashing with `No active hold found` on the confirmed hold.
* **Fix**: Removed `IDEMPOTENCY_LOCKS` and `synchronized(lock)`. Delegated atomic concurrency control to the database constraint. Added a short retry check in `createBooking` to seamlessly handle in-flight concurrent commits.

### Defect 2: JPA Transaction Poisoning on Duplicate Key Violation
* **Location**: `BookingRepositoryImpl.java`
* **Root Cause**: `insertIfAbsent` used `entityManager.createNativeQuery(...)` with an `INSERT INTO bookings ...`. When a duplicate key violation occurred, Hibernate's `EntityManager` intercepted the JDBC error and irreversibly marked the Spring transaction as `rollback-only`. Even though Java caught the exception, Spring threw `UnexpectedRollbackException: Transaction silently rolled back because it has been marked as rollback-only` upon method exit.
* **Fix**: Refactored `BookingRepositoryImpl` to use `JdbcTemplate`:
  - In PostgreSQL: `INSERT INTO bookings (...) ON CONFLICT (user_id, idempotency_key) DO NOTHING RETURNING id`. Returns empty without generating database errors.
  - In H2: Executed through `JdbcTemplate.update()`, catching `DuplicateKeyException` at the JDBC driver level without poisoning Hibernate's JPA persistence context.

---

## 3. Permanent Artifacts
- Java Test: `src/test/java/com/ticketrush/concurrency/Stage2ConcurrencyVerificationTest.java`
- k6 Load Script: `tests/load/stage2-oversell.js`
- Report: `test-reports/stage-2/stage_2_report.md`
