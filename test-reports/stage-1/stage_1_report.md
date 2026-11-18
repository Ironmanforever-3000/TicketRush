# Stage 1 Verification Report — Phase 0 & Phase 1 Baseline

## 1. Environment & Infrastructure Baseline
- **API Containers**: `ticketrush-api` (Port 8080), `ticketrush-api-b` (Port 8081)
- **Reverse Proxy**: `ticketrush-nginx` (Port 80)
- **Postgres Database**: `ticketrush-postgres` (Port 5433 on host)
- **Redis Cache/Stream**: `ticketrush-redis` (Port 6379)
- **Worker Daemon**: `ticketrush-worker` (internal network)

### Health Check Endpoint
- **Direct GET `/health`**: Returns `{"status":"UP"}` with HTTP 200 without authentication.
- **Architectural Finding**: Root `/health` performs a static `Map.of("status", "UP")` response without querying Postgres or Redis. For comprehensive subsystem health (Postgres SELECT 1 + Redis PING), `AdminController.health()` (`GET /api/v1/admin/health`) provides verified connection diagnostics.

## 2. Authentication & RBAC Baseline
- **Registration**: `POST /api/v1/auth/register`
  - Body: `{"name":"Stage1 Customer","email":"stage1_customer@test.com","password":"StageTest1!"}`
  - Response: `{"userId":113,"name":"Stage1 Customer","email":"stage1_customer@test.com","role":"CUSTOMER"}`
  - **Role Injection Defense Test**: Submitting `{"role":"ADMIN"}` in registration payload returns `{"userId":114,"name":"Hacker","email":"hacker@test.com","role":"CUSTOMER"}`. Client-side role tampering is completely prevented.
- **Organizer Elevation**:
  - Direct DB update: `UPDATE users SET role = 'ORGANIZER' WHERE email = 'stage1_organizer@test.com' RETURNING id, email, role;`
  - Login returns Bearer JWT with claims: `"role":"ORGANIZER"`, `"userId":115`.

## 3. Entity Creation Timing & 500-Seat Scale Test
- **Venue Creation (`POST /api/v1/venues`)**:
  - Request: 10 rows (A-J), 50 seats per row = 500 seats layout JSON
  - Timing: **201 ms**
  - Response: `{"id":3,"name":"Stage1 500-Seat Arena","city":"Hyderabad",...}`
- **Event Creation (`POST /api/v1/events`)**:
  - Request: Organizer ID 115, Title "Mega Rock Concert 500", Category "MUSIC"
  - Timing: **171 ms**
  - Response: `{"id":3,"organizerId":115,"title":"Mega Rock Concert 500",...}`
- **Show Creation (`POST /api/v1/shows`)**:
  - Request: Event 3, Venue 3, 500 seats generation via `SeatGenerator`, tier `STANDARD` ($50.00 USD)
  - Timing: **2960 ms** (includes generating and batch-inserting 500 seat records and tiers into Postgres)
  - DB Verification: `SELECT show_id, status, count(*) FROM seats WHERE show_id = 2 GROUP BY show_id, status;` -> exactly **500 AVAILABLE seats**.

## 4. SeatMap Performance & N+1 Prevention
- **GET `/api/v1/shows/2/seatmap` Benchmark (500 seats)**:
  - Trial 1 (Cold / Cache Fill): **694 ms** (Seats returned: 500)
  - Trial 2: **240 ms** (Seats returned: 500)
  - Trial 3: **181 ms** (Seats returned: 500) — **< 200 ms threshold achieved**
  - Trial 4: **143 ms** (Seats returned: 500) — **< 200 ms threshold achieved**
  - Trial 5: **154 ms** (Seats returned: 500) — **< 200 ms threshold achieved**
- **N+1 Prevention (`SeatMapQueryCountTest`)**:
  - Live Maven execution: `mvn test -Dtest=SeatMapQueryCountTest` -> `BUILD SUCCESS` (1 test run, 0 failures).
  - Hibernate query execution count: exactly **1 query** (`findByShowIdOrderByRowLabelAscSeatNumberAsc` using `JOIN FETCH s.tier`).
  - Total prepared statements: **5 statements** (bounded <= 6, independent of 20 tiers and 500 seats).
  - Proves zero N+1 database roundtrips.

## 5. Pagination Verification (`GET /api/v1/events`)
- `GET /api/v1/events?page=0&size=2`:
  - Returned 2 items, `totalElements: 3`, `totalPages: 2`, `first: true`, `last: false`
- `GET /api/v1/events?page=1&size=2`:
  - Returned 1 item (the 3rd event), `number: 1`, `first: false`, `last: true`

## 6. Input Validation & Error Contract Conformance
All error responses adhere to the standard contract:
`{"error":{"code":...,"message":...,"details":{...},"traceId":...}}`

1. **Missing Fields**:
   - Request: `POST /api/v1/auth/register` with `{}`
   - Result: HTTP 400 `VALIDATION_FAILED`, details: `{"password":"must not be blank","name":"must not be blank","email":"must not be blank"}`
2. **Negative Price**:
   - Request: `POST /api/v1/shows` with `priceCents: -500`
   - Result: HTTP 400 `VALIDATION_FAILED`, details: `{"tiers[0].priceCents":"must be greater than 0"}`
3. **Oversized String**:
   - Request: `POST /api/v1/venues` with 200-char name (max 150)
   - Result: HTTP 400 `VALIDATION_FAILED`, details: `{"name":"size must be between 0 and 150"}`
4. **Invalid Show Dates**:
   - Request: `POST /api/v1/shows` with `saleOpensAt` after `startsAt`
   - Result: HTTP 400 `VALIDATION_FAILED`, details: `{"saleOpensAt":"saleOpensAt must be before startsAt"}`

## 7. Defect Identified & Remediated
- **Defect**: PostgreSQL serial sequences were out of sync with tables containing pre-seeded migration data (`venues_pkey` and `events_pkey` collided with ID=1).
- **Remediation**: Executed sequence synchronization resetting all 11 database sequences to `COALESCE(MAX(id), 1) + 1`. All subsequent inserts succeeded cleanly.
