# TicketRush Phase 8 — Real Measured Results

All numbers, command outputs, and observations in this document come directly from real execution against the repository and target runtime environment.

---

## Stage 1: Dockerize (Completed)

### 1. Verified `pom.xml` Versions & Build Artifacts (Mandatory First Step)
- **`ticketrush/pom.xml` declarations**:
  - `org.springframework.boot:spring-boot-starter-parent`: **`4.1.1`** (newer than the Phase 8 guide's `Spring Boot 3.x` assumption)
  - `java.version`: **`21`**
- **Resolved Spring Boot `4.1.1` runtime dependency highlights** (`./mvnw dependency:tree -Dscope=runtime`):
  - `tomcat-embed-core:11.0.24`, `hibernate-core:7.4.5.Final`, `flyway-core:12.4.0`, `flyway-database-postgresql:12.4.0`, `lettuce-core:7.5.2.RELEASE`, `micrometer-core:1.17.1`, `com.google.zxing:core:3.5.4`, `com.google.zxing:javase:3.5.4`
- **`./mvnw clean package -DskipTests -B` real outputs in `ticketrush/target/`**:
  - `ticketrush-0.0.1-SNAPSHOT.jar`: **`74,137,163` bytes** (executable Spring Boot fat JAR produced by `spring-boot-maven-plugin:4.1.1:repackage`)
  - `ticketrush-0.0.1-SNAPSHOT.jar.original`: **`279,821` bytes** (renamed plain non-executable JAR)
  - The `Dockerfile` filters `find target -maxdepth 1 -type f -name '*.jar' ! -name '*-plain.jar'` and asserts a single file match so `.jar.original` or `-plain.jar` cannot be copied by accident.

### 2. Multi-Stage Dockerfile & Compatibility Verification
- **Builder Stage**: `maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320`
  - `./mvnw dependency:go-offline -B` cached in a separate layer before `COPY src ./src` (`96.0s` cold pull/download, `CACHED` on rebuild; Maven package step `7.764s`).
- **Runtime Stage**: `gcr.io/distroless/java21-debian13:nonroot@sha256:128bd878463537eef7771b50fecf68faace9089f654a2d233f1c4f344e6817d9`
  - Ships `OpenJDK Runtime Environment Temurin-21.0.13.1+2-LTS` on Debian 13 (glibc), non-root `UID 65532` by default.
  - Verified native libraries inside the distroless image (`docker export` + `tar -t`): `libawt.so`, `libawt_headless.so`, `libawt_xawt.so`, `libfontconfig.so.1.12.1`, `libfreetype.so.6.20.2`, `fonts-dejavu-core`, and `etc/ssl/certs/java/cacerts` (supporting `QrCodeGenerator` ZXing PNG output).
  - Build context transferred with `.dockerignore`: **`634.57kB`** (first build; `23.58kB` incremental).

### 3. Real Image Size & Non-Root Verification Outputs

| Metric | Prior Single-Stage (`ticketrush-api:latest`, `eclipse-temurin:21-jre-alpine`) | New Multi-Stage (`ticketrush:phase8`, `distroless/java21-debian13:nonroot`) | Delta |
| :--- | :--- | :--- | :--- |
| **`docker image inspect --format='{{.Size}}'`** *(content size)* | `143,227,000` bytes (`143.23 MB` / `136.59 MiB`) | **`130,176,293` bytes** (`130.18 MB` / `124.15 MiB`) | **`-13,050,707` bytes (`-9.11%`)** |
| **`docker images` `SIZE`** *(unpacked on-disk usage)* | `436 MB` | **`402 MB`** | **`-34 MB` (`-7.80%`)** |
| **`docker image inspect --format='{{.Config.User}}'`** | *(empty — runs as `root`)* | **`65532`** (`nonroot`) | Non-root enforced |

- **Under-250MB Target Assessment**:
  - Measured by `docker image inspect --format='{{.Size}}'` (`130,176,293` bytes = `130.18 MB` under Docker Desktop containerd snapshotter), the image is **under 250 MB**.
  - Measured by unpacked on-disk footprint (`docker images`: `402 MB`), it **exceeds 250 MB** on disk because the base Debian 13 + Temurin 21 JRE (`262 MB` unpacked, including `166 MB` JRE + `fonts-dejavu-core` + `libfreetype` + `tzdata`) plus the `74.1 MB` Spring Boot fat JAR totals `402 MB` unpacked (a custom `jlink` JRE retaining `java.desktop` for ZXing or GraalVM native image would be needed to bring unpacked disk size below 250 MB).
- **`docker run --rm --entrypoint id ticketrush:phase8`**:
  - Output (`exit=127`): `exec: "id": executable file not found in $PATH` (expected in distroless because `/usr/bin/id` and `/bin/sh` are intentionally omitted to reduce attack surface).
  - Non-root execution confirmed at runtime via `docker top verify_phase8` (`UID 65532`, `CMD java -jar /app/app.jar`) and Spring Boot startup log (`started by nonroot in /home/nonroot`).
- **Live Runtime Smoke Test (`ticketrush:phase8` container connected to `ticketrush_default`)**:
  - `GET /actuator/health` -> `{"groups":["liveness","readiness"],"status":"UP"}` (`HTTP 200`)
  - `GET /api/v1/events?page=0&size=1` -> `HTTP 200` (live PostgreSQL JSON payload)

---

## Stage 2: Health Checks & Externalized Config (Completed)

### 1. Actuator Dependency & Spring Boot `4.1.1` Probe Property Verification
- **`pom.xml`**: Confirmed `org.springframework.boot:spring-boot-starter-actuator` (`lines 33-36`) was already present; no duplicate dependency added.
- **Verified Spring Boot `4.1.1` Actuator Metadata & Bytecode (`spring-boot-health-4.1.1.jar`)**:
  - `management.endpoint.health.probes.enabled=true` and `management.endpoint.health.probes.add-additional-paths=true` confirmed valid in `spring-configuration-metadata.json`.
  - **Important Spring Boot `4.1.1` Compatibility Finding**: `AdditionalHealthEndpointPath.validateValue()` enforces `countOccurrencesOf("/") <= 1 && indexOf("/") <= 0` (`IllegalArgumentException: 'value' must contain only one segment.`). Multi-segment aliases such as `"server:/health/live"` fail application startup in Spring Boot `4.1.1`. Therefore configured canonical single-segment aliases `"server:/livez"` and `"server:/readyz"`, and permitted `/livez`, `/readyz`, `/actuator/health`, `/actuator/health/liveness`, and `/actuator/health/readiness` in `SecurityConfig` while retaining `show-details: when-authorized` and `show-components: when-authorized` (and `/actuator/**` restricted to `ROLE_ADMIN`).

### 2. Liveness vs Readiness Design (`docs/DECISIONS.md` #009)
- **Liveness (`/livez`, `/actuator/health/liveness`)**: `include: livenessState` only (zero external dependencies).
- **Readiness (`/readyz`, `/actuator/health/readiness`)**: `include: readinessState,postgres` backed by `PostgresHealthIndicator` (`SELECT 1` with a strict `2s` `CompletableFuture` ceiling so dead DB detection completes promptly instead of blocking up to HikariCP's `30s` `connectionTimeout`). Redis is **explicitly excluded** because Phase 6 already engineered fail-open browsing (`events`, `seatmap`) and fail-closed (`503`) mutation/login paths when Redis is down.

### 3. Externalized Configuration & Zero Hardcoded Secrets Audit
- **`src/main/resources/application.yml`**: Externalized `spring.datasource.url` (`${DB_URL}`), `spring.datasource.username` (`${DB_USERNAME}`), `spring.datasource.password` (`${DB_PASSWORD}`), `spring.data.redis.host` (`${REDIS_HOST:localhost}`), `spring.data.redis.port` (`${REDIS_PORT:6379}`), `server.port` (`${SERVER_PORT:8080}`), `app.websocket.allowed-origins` (`${WEBSOCKET_ALLOWED_ORIGINS:http://localhost:5173}`), `app.jwt.secret-base64` (`${JWT_SECRET_BASE64}`), and `app.ticket.secret` (`${TICKET_SECRET}`).
- **`src/test/resources/application.yml` & `TicketRushApplicationTests`**: Replaced literal test datasource/JWT/ticket strings with `${TEST_DB_URL}`, `${TEST_DB_USERNAME}`, `${TEST_DB_PASSWORD}`, `${JWT_SECRET_BASE64}`, and `${TICKET_SECRET}`, supplied per-JVM ephemerally via `TestEphemeralSecretsEnvironmentPostProcessor` (`SecureRandom`, registered in `src/test/resources/META-INF/spring.factories` under `org.springframework.boot.EnvironmentPostProcessor`).
- **Missing-Secret Fail-Fast Container Verification**:
  - Booting `ticketrush:phase8` without `JWT_SECRET_BASE64` exited immediately with code **`1`**:
    `Caused by: org.springframework.util.PlaceholderResolutionException: Could not resolve placeholder 'JWT_SECRET_BASE64' in value "${JWT_SECRET_BASE64}" <-- "${app.jwt.secret-base64}"`

### 4. Graceful Shutdown & Worker Drain Timeout Ordering
- `app.worker.shutdown-drain-timeout-ms` (`StreamConsumerRunner.java`, `application.yml`, `application-worker.yml`): **`35000` ms (`35s`)**
- `server.shutdown`: **`graceful`**
- `spring.lifecycle.timeout-per-shutdown-phase`: Updated from `30s` (`application.yml`) / `40s` (`application-worker.yml`) to **`45s` (`45000` ms)** — **`10,000 ms` longer than the worker's `35,000 ms` drain timeout**, guaranteeing in-flight stream jobs are not cut off mid-drain.

### 5. Real Probe & Test Outputs
- **Live Container Probe Verification (`ticketrush:phase8`, unauthenticated `curl.exe`)**:
  - **Baseline (`ticketrush-postgres` UP, `ticketrush-redis` UP)**:
    - `GET /livez` -> `{"status":"UP"}` (`HTTP:200`)
    - `GET /readyz` -> `{"status":"UP"}` (`HTTP:200`)
    - `GET /actuator/health/liveness` -> `{"status":"UP"}` (`HTTP:200`)
    - `GET /actuator/health/readiness` -> `{"status":"UP"}` (`HTTP:200`)
    - `GET /actuator/health` -> `{"groups":["liveness","readiness"],"status":"UP"}` (`HTTP:200`, no component details leaked)
  - **Redis Stopped (`docker stop ticketrush-redis`, Postgres UP)**:
    - `GET /livez` -> `{"status":"UP"}` (`HTTP:200`)
    - `GET /readyz` -> `{"status":"UP"}` (`HTTP:200`)
    - `GET /actuator/health/readiness` -> `{"status":"UP"}` (`HTTP:200`)
    - `GET /api/v1/events?page=0&size=1` -> returned live PostgreSQL JSON payload (`Grand Concert`) in degraded mode without Redis
  - **PostgreSQL Stopped (`docker stop ticketrush-postgres`, Redis UP)**:
    - `GET /readyz` -> `{"status":"DOWN"}` (`HTTP:503`, measured response time **`2087ms`**)
    - `GET /actuator/health/readiness` -> `{"status":"DOWN"}` (`HTTP:503`)
    - `GET /livez` -> `{"status":"UP"}` (`HTTP:200`)
    - `GET /actuator/health/liveness` -> `{"status":"UP"}` (`HTTP:200`)
- **Automated Test Verification**:
  - `./mvnw test -Dtest="TicketRushApplicationTests,RoleAuthorizationTest,OrganizerControllerTest"`: **`Tests run: 11, Failures: 0, Errors: 0, Skipped: 0`**
  - `./mvnw test -Dtest="Stage3SecurityAndRbacVerificationTest"` (with Redis Testcontainers): **`Tests run: 7, Failures: 0, Errors: 0, Skipped: 0`**

