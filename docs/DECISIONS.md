# Design Decisions

## 001 — Child-to-parent JPA relationships
We use mostly unidirectional child-to-parent relationships instead of bidirectional collections.

Reason:
- avoid huge object graphs
- reduce accidental lazy loading
- make query intent explicit
- reduce serialization problems

## 002 — Flyway owns schema changes
JPA Hibernate does not create schema. Flyway migrations are the source of schema evolution.

## 003 — Integer money representation
Money is stored as integer paise/cents rather than floating point numbers.

## Phase 2 — Naive concurrency experiment

The Seat entity contains an optimistic-locking version field from Phase 1.

For the initial race-condition experiment, the naive hold update
uses a repository-level update that does not include the version
predicate. This is intentional: the purpose of the experiment is
to reproduce the read-then-write race before implementing the
correct atomic solution.

The @Version mechanism remains part of the domain model and will
be evaluated separately as part of the concurrency/locking study.

## 004 — Deadlock Prevention via Seat Normalization

We establish a canonical ascending seat-ID order for multi-seat locking/acquisition operations, preventing circular wait caused by inconsistent lock ordering.

Example:
Requested: `[9, 5]`
Normalized: `[5, 9]`

Reason:
Two transactions acquiring the same seats in different orders can create a circular wait.

Transaction A: `5` $\rightarrow$ waits for `9`
Transaction B: `9` $\rightarrow$ waits for `5`

PostgreSQL detects this cycle and aborts one transaction.

By always acquiring seats in ascending ID order:
Transaction A: `5` $\rightarrow$ `9`
Transaction B: `5` $\rightarrow$ `9`

One transaction may wait for the other, but they cannot form this particular circular wait. This ordering rule is therefore a strict part of the concurrency contract for multi-seat operations.

## 005 — Hold Expiry Sweeper

The hold expiry sweeper runs every 10 seconds on each application instance.

Current design:
- PostgreSQL is the source of truth.
- Expired seats are released with one conditional UPDATE.
- The UPDATE only targets rows where:
  - `status = 'HELD'`
  - `hold_expires_at < now()`
- The query uses `RETURNING id` to obtain the exact seats released.

Multiple replicas may execute the sweeper simultaneously.

This is currently safe because the update is conditional and idempotent:
once one replica changes a seat from `HELD` to `AVAILABLE`, another replica no longer matches the `WHERE` clause.

We intentionally do not add a distributed lock at this stage.

Future options:
- Redis distributed lock
- `SELECT ... FOR UPDATE SKIP LOCKED`

## 006 - Booking Idempotency

Booking confirmation uses a client-provided UUID
Idempotency-Key.

The database enforces UNIQUE(idempotency_key).

The application does not rely on a check-then-insert
sequence for correctness.

The booking operation is transactional:

1. create booking
2. transition HELD -> SOLD
3. create booking_seats rows
4. create BOOKING_CONFIRMED outbox event
5. commit

A retry using the same idempotency key returns the existing
booking with HTTP 200.

A new idempotency key competing for the same held seat
must fail with SEAT_UNAVAILABLE.

The seat update also checks ownership and expiration directly
against the seats table.

## 007 - Outbox Pattern for Booking Events

We use the Transactional Outbox pattern to guarantee event
delivery without two-phase commit (2PC) or distributed transactions.

The booking transaction writes a row to the outbox table.
A scheduled worker polls for rows where published_at IS NULL,
publishes them to the event bus, and then updates published_at.

Because we publish before marking the row as published, a crash
during the window between those two operations results in duplicate
delivery. Therefore, the system guarantees AT-LEAST-ONCE delivery,
and all downstream consumers must be idempotent.

## 008 - Where bugs usually hide in this design (Caveats)

- **The Payment Gap:** Between "payment succeeded" and "Tx2 confirms the booking" there's a window where a crash leaves a charged customer with a PENDING booking. A reconciliation job is necessary to sweep old PENDING bookings and ask the payment service what happened.
- **Payment Timeouts:** A payment timeout is not a failure. Treat it as unknown, and don't release the seats until you know.
- **Expiry Sweeper vs Confirm:** The 10-second expiry sweeper can release a seat while its payment is in flight. Confirm must check `held_expires_at > now()` and the affected-row count, and if the seat was lost, mark the booking failed and refund.
- **Idempotency Scope:** The unique constraint is `(user_id, idempotency_key)`, not the key alone. One user's key cannot return another user's booking.
- **Idempotency Flow:** Only the request that wins the insert may call payment. A duplicate that arrives while the booking is PENDING should get the current state back. The same key with a different body should be rejected.
- **Database Backstop:** A unique constraint on `booking_seats (seat_id)` ensures a seat can appear in only one confirmed booking, plus a `CHECK` that `HELD` implies `held_by` and `held_expires_at` are set. This mathematically proves no oversell instead of just asserting it in application code.

## 009 — Readiness vs Liveness Probes & Dependency Isolation

We split Kubernetes health probes strictly into independent `liveness` and `readiness` groups under Spring Boot Actuator:

- **Liveness (`/livez`, `/actuator/health/liveness`)** checks **`livenessState` only** (zero external dependencies: no PostgreSQL, no Redis).
  - **Reasoning:** A Pod restart cannot heal an external PostgreSQL or Redis outage. Making liveness depend on downstream infrastructure triggers cascading restart storms across all replicas and creates thundering-herd reconnection spikes when the dependency recovers.
- **Readiness (`/readyz`, `/actuator/health/readiness`)** checks **`readinessState` + `postgres` (`PostgresHealthIndicator` with a 2-second bounded `SELECT 1`)** and **explicitly excludes Redis**.
  - **Reasoning for including PostgreSQL:** PostgreSQL is the durable, authoritative source of truth for holds, bookings, tickets, shows, and ownership; without PostgreSQL, nearly every API request fails. Bounding the readiness query to 2s avoids blocking kubelet probes up to HikariCP's 30s `connectionTimeout`.
  - **Reasoning for excluding Redis:** Phase 6 intentionally implemented per-path graceful degradation in `RateLimitInterceptor`, `CacheAsideService`, `SeatMapCache`, and `RedisHoldFastPath`. When Redis is unavailable, read traffic (`GET /api/v1/events`, `GET /api/v1/shows/{id}/seatmap`) fails open and falls back cleanly to PostgreSQL, while write/auth traffic (`holds`, `bookings`, `login`) fails closed with HTTP `503`. Including Redis in readiness would evict healthy Pods from Service endpoints during a transient Redis blip and defeat the degraded-mode design.
- **Spring Boot `4.1.1` probe alias validation:** `AdditionalHealthEndpointPath.validateValue()` enforces single-segment paths (`'value' must contain only one segment.`), rejecting multi-segment aliases such as `"server:/health/live"`. We therefore configure `"server:/livez"` and `"server:/readyz"` (matching Spring Boot 4's `AvailabilityProbesHealthEndpointGroups` defaults) and permit `/livez`, `/readyz`, `/actuator/health`, `/actuator/health/liveness`, and `/actuator/health/readiness` in `SecurityConfig` while keeping `show-details: when-authorized` and `show-components: when-authorized`.
- **Shutdown ordering:** `server.shutdown=graceful` and `spring.lifecycle.timeout-per-shutdown-phase=45s` (`45,000 ms`) exceed `StreamConsumerRunner`'s `app.worker.shutdown-drain-timeout-ms=35000` (`35,000 ms`) by 10 seconds so in-flight HTTP requests and Redis Stream consumer jobs finish draining cleanly on `SIGTERM`.

## 010 — Separate Flyway Migration Job & HPA Scaling Signals

1. **Dedicated `migrate` profile & Kubernetes `Job` (vs. per-Pod boot migration):**
   - `spring.flyway.enabled` is explicitly `false` on default/`api` and `worker` runtime profiles, and `true` ONLY under `--spring.profiles.active=migrate`.
   - `FlywayMigrationRunner` (`@Profile("migrate")`, `CommandLineRunner`) with `spring.main.web-application-type=none` and `@Profile("!migrate")` on `SchedulingConfig` + API/Redis/WebSocket beans runs `flyway.migrate()` exactly once and calls `System.exit(0)` on success or `System.exit(1)` on error, without starting Netty/Tomcat, Redis Stream listeners, or scheduled jobs.
   - This prevents concurrent Flyway lock races across scaling replicas and allows the CD pipeline to halt rolling updates immediately if schema migration fails.
2. **CPU-based HPA v1 & future signal evolution:**
   - The initial `HorizontalPodAutoscaler` (`autoscaling/v2`, `minReplicas: 2`, `maxReplicas: 6`) scales on CPU utilization (`70%`) because CPU metrics are built into Kubernetes `metrics-server` without custom Prometheus Adapter wiring.
   - **Limitation & next evolution:** Ticket rush bottlenecks often manifest in HTTP request concurrency/latency (`http_server_requests_seconds`), HikariCP connection wait (`hikaricp_connections_pending`), or Redis Stream consumer lag (`XPENDING` / `XLEN`) before Pod CPU saturates. Once the Prometheus Adapter or KEDA is added, scale the API Deployment on request-rate/p99 latency and the worker Deployment on Redis Stream consumer lag.


