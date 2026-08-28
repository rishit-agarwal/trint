# syntax=docker/dockerfile:1.7
# =============================================================================
# fraud-scoring-service
#
# Multi-stage. The dependency layer is resolved before the source copy, so an
# ordinary code change does not re-download the world.
# =============================================================================

# --- build ------------------------------------------------------------------
FROM eclipse-temurin:21-jdk AS build

WORKDIR /workspace

# Wrapper and build scripts first: these change rarely, so the dependency
# resolution below stays cached across source edits.
COPY gradlew ./
COPY gradle gradle
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY services/common-avro/build.gradle.kts services/common-avro/
COPY services/replay-producer/build.gradle.kts services/replay-producer/
COPY services/fraud-scoring-service/build.gradle.kts services/fraud-scoring-service/
COPY services/ledger-service/build.gradle.kts services/ledger-service/
COPY services/audit-service/build.gradle.kts services/audit-service/

RUN chmod +x gradlew && \
    ./gradlew :services:fraud-scoring-service:dependencies --no-daemon > /dev/null 2>&1 || true

COPY services/common-avro/src services/common-avro/src
COPY services/fraud-scoring-service/src services/fraud-scoring-service/src

# Tests are not run here. The parity gate needs the model and fixture, which are
# mounted at runtime rather than baked in; `./gradlew test` on the host is the
# gate, and CI runs it there with the artefacts present.
RUN ./gradlew :services:fraud-scoring-service:bootJar --no-daemon -x test

# --- runtime ----------------------------------------------------------------
# Jammy, NOT Alpine. ONNX Runtime's native library links against glibc; musl
# fails at runtime rather than at build time, which is a considerably worse
# place to discover it.
FROM eclipse-temurin:21-jre-jammy AS runtime

RUN groupadd --gid 10001 tip && \
    useradd --uid 10001 --gid tip --no-create-home --shell /usr/sbin/nologin tip && \
    apt-get update && \
    apt-get install -y --no-install-recommends curl && \
    rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY --from=build /workspace/services/fraud-scoring-service/build/libs/*.jar /app/app.jar

# The model is mounted read-only at /models, never copied in: swapping a model
# version is then a volume change and a restart rather than an image rebuild.
RUN mkdir -p /models && chown -R tip:tip /app /models

USER 10001

EXPOSE 8082

# -XX:+UseSerialGC: single-container workload with a small heap. G1's bookkeeping
#   overhead is not repaid below roughly 512 MB.
# -XX:+ExitOnOutOfMemoryError: die rather than limp. A JVM thrashing on OOM keeps
#   its Kafka session alive and holds partitions it cannot drain, which is worse
#   for the pipeline than a restart and rebalance.
# SERIALIZABLE_PACKAGES: Avro 1.12's class-security validator rejects untrusted
#   packages, and KafkaAvroDeserializer with specific.avro.reader=true hits it on
#   the first message. Set here as well as in main() so the image and a locally
#   run jar behave identically.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError \
-Dorg.apache.avro.SERIALIZABLE_PACKAGES=com.tip.avro \
-Djava.security.egd=file:/dev/./urandom"

HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=6 \
    CMD curl -sf http://localhost:8082/actuator/health/readiness || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
