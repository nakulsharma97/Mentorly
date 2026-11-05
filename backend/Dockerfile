# ── Build stage ─────────────────────────────────────────────────────────────
FROM maven:3.9-eclipse-temurin-21-jammy AS build

WORKDIR /workspace

# Dependency layer: resolved from pom.xml alone, so editing a source file no
# longer re-downloads every dependency on the next build.
COPY pom.xml ./
RUN mvn -B -ntp dependency:go-offline

COPY src ./src

# Tests run in CI (backend-ci.yml) before this image is built.
RUN mvn -B -ntp clean package -Dmaven.test.skip=true

# ── Runtime stage ───────────────────────────────────────────────────────────
FROM eclipse-temurin:21-jre-jammy

# curl exists only for the HEALTHCHECK below. The Temurin JRE image ships no
# HTTP client we can rely on, so install it explicitly instead of assuming one.
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl \
 && rm -rf /var/lib/apt/lists/*

# Unprivileged runtime account. The application writes uploads relative to its
# working directory (FileUploadController → uploads/chat, AdminResetService →
# uploads/{chat,certificates}), so those directories are created and owned here
# before the process drops root. Nothing else on the filesystem is writable by
# this user; the JVM's temp files go to the world-writable /tmp.
RUN groupadd --gid 10001 mentorly \
 && useradd --uid 10001 --gid mentorly --no-create-home --shell /usr/sbin/nologin mentorly

WORKDIR /app

COPY --from=build /workspace/target/*.jar /app/app.jar

RUN mkdir -p /app/uploads/chat /app/uploads/certificates \
 && chown -R mentorly:mentorly /app

USER mentorly

ENV SPRING_PROFILES_ACTIVE=prod

EXPOSE 8080

# JVM flags come from the environment (render.yaml sets JAVA_TOOL_OPTIONS,
# docker-compose can set JAVA_OPTS-style values the same way); the entrypoint
# deliberately hard-codes none so they stay overridable per service.
#
# /actuator/health is permitAll in SecurityConfig and is the same endpoint
# render.yaml uses as healthCheckPath. The start period covers Flyway
# migrations on a cold database.
HEALTHCHECK --interval=30s --timeout=5s --start-period=90s --retries=3 \
  CMD curl --fail --silent --show-error http://127.0.0.1:8080/actuator/health || exit 1

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
