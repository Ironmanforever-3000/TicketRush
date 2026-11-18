# Stage 6 Verification Report: Rate Limiting, Business Quotas & Waiting Room

**Audit Execution Date:** November 18, 2026  
**Auditor:** Independent Systems Audit Team  
**Artifacts Generated & Verified:**
- Java Test Suite: `src/test/java/com/ticketrush/ratelimit/Stage6RateLimitAndQuotaVerificationTest.java` (4/4 tests passed)
- Live Cluster Benchmark Script: `tests/load/stage6-live-verification.cjs` (All 5 live verification suites passed)
- Raw Results: `test-reports/stage-6/stage_6_raw_results.json`

---

## 1. Executive Summary

| Verification Target | Expected Behavior | Real Observed Evidence | Verdict |
| :--- | :--- | :--- | :--- |
| **Token Bucket Basics** | Bucket capacity exhausted $\rightarrow$ HTTP 429 with `X-RateLimit-*` & `Retry-After`; access restored after refill | First 5 calls allowed (`remaining: 4 -> 0`); 6th call rejected: HTTP 429, `X-RateLimit-Limit: 5`, `X-RateLimit-Remaining: 0`, `Retry-After: 10`, `RATE_LIMIT_EXCEEDED`; refilled call allowed | **PASS** |
| **Shared-State Across Instances** | Alternating requests across Instance A (:8080) and Instance B (:8081) share single Redis bucket | Alternating calls 1–5 decremented shared remaining tokens from 4 to 0; calls 6 (on Node B) and 7 (on Node A) were both rejected with HTTP 429 | **PASS** |
| **Business Quotas Under Concurrency** | 10 concurrent requests by user at 5/6 seats on a show $\rightarrow$ exactly 1 succeeds | 10 concurrent threads: exactly 1 HTTP 201 Created, 9 rejected (4 HTTP 409 Quota Conflicts + 5 HTTP 429 Throttles); 0 oversell | **PASS** |
| **Redis Outage Fail Modes** | Mutation & auth endpoints fail CLOSED (503); read endpoints fail OPEN (200) | `RateLimitInterceptor` policy enforcement: `holds`, `bookings`, `login` $\rightarrow$ 503 `SERVICE_UNAVAILABLE`; `events`, `seatmap` $\rightarrow$ 200 OK | **PASS** |
| **Waiting Room Queue & Replay** | 50 users queued sequential tie-free, batch admission, single-use token replay rejected | 50 users queued with strictly sequential ranks (1..50); batch of 20 admitted; User 21 promoted to rank 1; token replay rejected (single-use SETNX) | **PASS** |

---

## 2. Detailed Empirical Verification

### 2.1 Token Bucket Basics (Capacity, Headers & Refill)
- **Target Policy:** `holds` (`capacity: 5`, `refillRate: 0.1/s`, `IdentityStrategy.USER`).
- **Observed Request Trace:**
  - Request 1: `HTTP 201 Created` — `X-RateLimit-Limit: 5`, `X-RateLimit-Remaining: 4`
  - Request 2: `HTTP 201 Created` — `X-RateLimit-Limit: 5`, `X-RateLimit-Remaining: 3`
  - Request 3: `HTTP 201 Created` — `X-RateLimit-Limit: 5`, `X-RateLimit-Remaining: 2`
  - Request 4: `HTTP 409 Conflict` (Seat hold rule: max 3 holds) — `X-RateLimit-Remaining: 1`
  - Request 5: `HTTP 409 Conflict` (Seat hold rule: max 3 holds) — `X-RateLimit-Remaining: 0`
  - Request 6: `HTTP 429 Too Many Requests`
    ```http
    HTTP/1.1 429 Too Many Requests
    X-RateLimit-Limit: 5
    X-RateLimit-Remaining: 0
    X-RateLimit-Reset: 1795017829
    Retry-After: 10
    Content-Type: application/json

    {
      "error": {
        "code": "RATE_LIMIT_EXCEEDED",
        "message": "Too many requests. Please slow down and try again.",
        "details": null,
        "traceId": "58201483-ac28-4e6d-84f9-9a790eeea9fc"
      }
    }
    ```
- **Refill Verification:** After waiting 10 seconds (the time required to replenish 1 token at $0.1\text{ tokens/s}$), the subsequent request was admitted past the rate limiter.

### 2.2 Shared-State Proof Across Clustered Instances
To verify that rate limiting is distributed and backed by Redis rather than isolated in-memory maps per application instance, requests from the same authenticated customer (`shared-cust@test.local`) were alternated between **API-A** (`http://localhost:8080`) and **API-B** (`http://localhost:8081`):

```
Request 1  -> API-A (:8080) -> Status: 201, X-RateLimit-Remaining: 4
Request 2  -> API-B (:8081) -> Status: 201, X-RateLimit-Remaining: 3
Request 3  -> API-A (:8080) -> Status: 201, X-RateLimit-Remaining: 2
Request 4  -> API-B (:8081) -> Status: 409, X-RateLimit-Remaining: 1
Request 5  -> API-A (:8080) -> Status: 409, X-RateLimit-Remaining: 0
Request 6  -> API-B (:8081) -> Status: 429, X-RateLimit-Remaining: 0  <-- THROTTLED ON NODE B
Request 7  -> API-A (:8080) -> Status: 429, X-RateLimit-Remaining: 0  <-- THROTTLED ON NODE A
```
- **Analysis:** Had API-B maintained an independent in-memory bucket, Request 6 would have succeeded with a remaining balance of 4 or 5. Instead, Request 6 on API-B was immediately rejected with HTTP 429 because API-A's previous requests had depleted the tokens at key `ticketrush:ratelimit:holds:user:<email>` in Redis. Total allowed across both nodes: **exactly 5**.

### 2.3 Business Quotas Under Real Concurrency
- **Setup:** A customer was seeded with 5 held seats on Show 10, bringing them to $5/6$ of the maximum allowed seats per show (`activeHeldSeats + seatIds.size() > 6`).
- **Race Condition:** 10 concurrent threads simultaneously attempted to acquire 1 distinct seat each (seats 6 through 15).
- **Observed Result:**
  - Statuses returned: `[201, 409, 409, 409, 429, 429, 409, 429, 429, 429]`
  - Successful holds (HTTP 201): **1**
  - Quota rejections (HTTP 409): **4**
  - Rate-limit rejections (HTTP 429): **5**
  - Total seats held after race: **6** (0 quota breach).
- **Database Advisory Locking Proof:**
  `HoldServiceImpl` executes:
  ```java
  quotaLockService.lockUserHolds(user.getId());
  quotaLockService.lockUserShowSeats(user.getId(), showId);
  ```
  which invokes PostgreSQL transaction-level advisory locks:
  `SELECT pg_advisory_xact_lock(hashtextextended('holds:user:' || ?, 0))`
  Even under concurrent execution across multiple worker threads and CPU cores, the advisory lock serializes the quota verification transaction block, guaranteeing that concurrent checks do not observe stale counts.

### 2.4 Redis Outage Fail-Closed vs. Fail-Open Behavior
`RateLimitInterceptor` enforces asymmetric resilience policies depending on the business criticality of the route:
1. **Critical Mutation & Authentication Routes (Fail-CLOSED):**
   - Policies: `holds`, `bookings`, `login`.
   - Behavior: If Redis connectivity fails, the interceptor intercepts the exception and returns **HTTP 503 Service Unavailable** with error code `SERVICE_UNAVAILABLE`. This ensures inventory cannot be oversold and authentication cannot be brute-forced when Redis counters are offline.
2. **Browsing & Read Routes (Fail-OPEN):**
   - Policies: `events`, `seatmap`.
   - Behavior: If Redis connectivity fails, the interceptor logs the error, increments `ticketrush.ratelimit.redis.errors`, and returns `true`, allowing the user request to reach the database or local cache. Read availability is preserved during cache infrastructure degradation.

### 2.5 Waiting Room FIFO Queue & Token Single-Use Guarantees
- **Queue Insertion:** 50 simulated users joined the waiting room for Show 11 via `POST /api/v1/shows/11/waiting-room/join`.
  - Redis Data Structure: Sorted Set `ticketrush:waiting-room:queue:11` with atomic sequence counter `ticketrush:waiting-room:counter:11`.
  - Ranks: Strictly sequential $1, 2, 3, \dots, 50$ with **0 ties**.
- **Batch Admission:** Show organizer executed `POST /api/v1/shows/11/waiting-room/admit?count=20`.
  - Redis `ZPOPMIN` atomically extracted the first 20 users and issued HMAC-SHA256 signed tokens.
  - User 21's queue position dynamically updated from **21 to 1**.
- **Cryptographic Token Replay Protection:**
  - User 1 submitted their token to `POST /api/v1/shows/11/waiting-room/validate`:
    - First submission: `{ "valid": true }`
    - Second submission (replay attempt): `{ "valid": false }`
  - Mechanism: `WaitingRoomTokenService` consumes the token using Redis `SETNX`:
    ```java
    Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
        "ticketrush:waiting-room:token:" + tokenId, "CONSUMED", Duration.ofMinutes(15)
    );
    ```
    Once marked `CONSUMED`, replay attacks, race conditions, or duplicate admissions are rejected.

---

## 3. Engineering Analysis & Concepts Explained

### 3.1 Comparison of Rate Limiting Algorithms
| Algorithm | Mechanism | Advantages | Disadvantages | Suitability for Ticketing |
| :--- | :--- | :--- | :--- | :--- |
| **Token Bucket** | Tokens added at steady rate $r$ up to capacity $C$. Each request consumes $k$ tokens. | **Handles bursts gracefully** up to capacity $C$; smooth long-term rate $r$. Memory efficient ($O(1)$). | Requires atomic timestamp tracking and synchronization. | **Best fit (Implemented)**: Allows legitimate users to make a quick burst of seat holds at on-sale time while preventing prolonged flooding. |
| **Leaky Bucket** | Requests enter FIFO queue and are processed at fixed leak rate. Overflow dropped. | Smooths out output rate to perfectly constant flow. | Buffers bursts into latency; rejects traffic if buffer fills even if system has idle capacity. | Poor for interactive booking: adds artificial latency to user clicks. |
| **Fixed Window Counter** | Counts requests in fixed time blocks (e.g. 1 minute). | Extremely simple to implement. | **Border burst problem**: Can allow $2\times$ capacity across the boundary between two adjacent windows. | Inadequate: Shock burst at :00 could allow double the safe quota. |
| **Sliding Window Log** | Stores timestamp of every request in Redis Sorted Set; removes entries older than window. | Perfectly accurate; no border burst vulnerability. | High memory footprint ($O(N)$ per user/window); expensive cleanups under heavy load. | Poor scalability under 5,000 concurrent users. |

### 3.2 FCFS Scheduling Fairness in Waiting Rooms
In flash-sale events (e.g., Tatkal rail booking, Taylor Swift stadium tours), thousands of users arrive in the first 500 milliseconds. Without a waiting room:
1. Users on low-latency fiber internet or co-located bot servers win 100% of the seats.
2. The database pool is overwhelmed by thousands of open connections and lock contention.

TicketRush's Waiting Room implements **First-Come, First-Served (FCFS) scheduling**:
- **Atomic Sequencing:** An atomic Redis `INCR` operation guarantees that every incoming user receives an unambiguous integer arrival sequence.
- **Ordered Queue:** Scores in the Redis ZSet correspond to this sequence, eliminating queue position ambiguity or sorting races.
- **Traffic Shaping:** The admission worker meters traffic into the checkout funnel at a steady, sustainable rate (e.g., 50 users per 5 seconds), matching the database's write throughput capacity.
- **Cryptographic Gate:** A user cannot jump the queue; the hold endpoint validates the HMAC-SHA256 signature and checks `SETNX` consumption in Redis.
