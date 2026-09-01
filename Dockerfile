# syntax=docker/dockerfile:1.7
# =============================================================================
# One Dockerfile, parameterised by SERVICE.
#
# Four near-identical Dockerfiles drift: someone fixes a JVM flag in one and not
# the others, and the difference only shows up under load in whichever service
# was missed. A single file with a build arg cannot drift.
#
#   docker build --build-arg SERVICE=ledger-service -t tip/ledger-service .
# =============================================================================

ARG SERVICE

# --- build ------------------------------------------------------------------
FROM eclipse-temurin:21-jdk-noble AS build
ARG SERVICE

WORKDIR /workspace

# Build scripts first: these change rarely, so dependency resolution stays
# cached across ordinary source edits.
COPY gradlew ./
COPY gradle gradle
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY services/common-avro/build.gradle.kts services/common-avro/
COPY services/replay-producer/build.gradle.kts services/replay-producer/
COPY services/fraud-scoring-service/build.gradle.kts services/fraud-scoring-service/
COPY services/ledger-service/build.gradle.kts services/ledger-service/
COPY services/audit-service/build.gradle.kts services/audit-service/

RUN chmod +x gradlew && \
    ./gradlew ":services:${SERVICE}:dependencies" --no-daemon > /dev/null 2>&1 || true

COPY services services

# Tests are not run here. The parity gate needs the model and fixture, which are
# mounted at runtime rather than baked in; `./gradlew test` on the host is the
# gate and CI runs it there with the artefacts present.
RUN ./gradlew ":services:${SERVICE}:bootJar" --no-daemon -x test && \
    cp "services/${SERVICE}/build/libs/${SERVICE}-0.1.0.jar" /workspace/app.jar

# --- runtime ----------------------------------------------------------------
# Noble (Ubuntu 24.04 LTS), NOT Alpine. ONNX Runtime's native library links glibc; musl fails at
# runtime rather than at build time, which is a much worse place to find out.
FROM eclipse-temurin:21-jre-noble AS runtime
ARG SERVICE
ENV SERVICE=${SERVICE}

RUN groupadd --gid 10001 tip && \
    useradd --uid 10001 --gid tip --no-create-home --shell /usr/sbin/nologin tip && \
    apt-get update && \
    apt-get install -y --no-install-recommends curl && \
    rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY --from=build /workspace/app.jar /app/app.jar
RUN mkdir -p /models && chown -R tip:tip /app /models

USER 10001

# -XX:+UseSerialGC        small heap, single-container workload; G1's bookkeeping
#                         is not repaid below roughly 512 MB
# -XX:+ExitOnOutOfMemoryError  die rather than limp. A JVM thrashing on OOM keeps
#                         its Kafka session alive and holds partitions it cannot
#                         drain, which hurts the pipeline more than a restart
# SERIALIZABLE_PACKAGES   Avro 1.12's class-security validator rejects untrusted
#                         packages; KafkaAvroDeserializer hits it on message one
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError \
-Dorg.apache.avro.SERIALIZABLE_PACKAGES=com.tip.avro \
-Djava.security.egd=file:/dev/./urandom"

ENV SERVER_PORT=8080
HEALTHCHECK --interval=10s --timeout=5s --start-period=90s --retries=8 \
    CMD curl -sf "http://localhost:${SERVER_PORT}/actuator/health/readiness" || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
