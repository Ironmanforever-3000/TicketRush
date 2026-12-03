# syntax=docker/dockerfile:1

# --- Stage 1: Build & Dependency Cache ---
# Verified against ticketrush/pom.xml:
#   spring-boot-starter-parent: 4.1.1 | java.version: 21
#   Repackaged artifact: target/ticketrush-0.0.1-SNAPSHOT.jar (+ .jar.original)
FROM maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320 AS builder
WORKDIR /app

# Cache Maven dependencies separately from source so source edits do not invalidate dependency layers
COPY pom.xml .
COPY .mvn/ .mvn/
COPY mvnw .
RUN chmod +x mvnw && ./mvnw dependency:go-offline -B

# Compile & repackage Spring Boot executable fat JAR (explicitly excluding plain/.original artifacts)
COPY src ./src
RUN ./mvnw clean package -DskipTests -B && \
    JAR_FILE=$(find target -maxdepth 1 -type f -name '*.jar' ! -name '*-plain.jar') && \
    test -n "$JAR_FILE" && \
    test "$(echo "$JAR_FILE" | wc -l)" -eq 1 && \
    cp "$JAR_FILE" /app/app.jar

# --- Stage 2: Minimal Non-Root Runtime ---
# OpenJDK Temurin 21.0.13.1-LTS on Debian 13 (glibc), runs as nonroot (UID 65532) by default
FROM gcr.io/distroless/java21-debian13:nonroot@sha256:128bd878463537eef7771b50fecf68faace9089f654a2d233f1c4f344e6817d9
WORKDIR /app

COPY --from=builder --chown=65532:65532 /app/app.jar /app/app.jar

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
