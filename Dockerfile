# syntax=docker/dockerfile:1
# The build output does not depend on the CPU, so a multi-platform release builds it once, on the builder's own.
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
# H2-03: the OpenTelemetry Java agent, pinned, verified against its published SHA-256 (the build fails on a mismatch).
# Same digest on Maven Central (.sha256) and on the GitHub release asset v2.34.0. Bump version and hash together, and
# keep opentelemetry.version in pom.xml on the API version that agent release is built on.
ARG OTEL_JAVAAGENT_VERSION=2.34.0
ARG OTEL_JAVAAGENT_SHA256=da44154cea128257779c8a782b9651fd7c0c6aa177cd3810f9a867ac8509555d
RUN curl -fsSL --retry 5 -o opentelemetry-javaagent.jar \
      "https://repo1.maven.org/maven2/io/opentelemetry/javaagent/opentelemetry-javaagent/${OTEL_JAVAAGENT_VERSION}/opentelemetry-javaagent-${OTEL_JAVAAGENT_VERSION}.jar" \
    && echo "${OTEL_JAVAAGENT_SHA256}  opentelemetry-javaagent.jar" | sha256sum -c -
# Entrypoint and version file without Windows line endings (a CRLF checkout would break /bin/sh).
COPY VERSION docker/entrypoint.sh ./
RUN sed -i 's/\r$//' entrypoint.sh && tr -d '[:space:]' < VERSION > VERSION.clean
# Maven options, including the retries for transient repository errors (docs/cicd.md section 6).
COPY .mvn .mvn
COPY pom.xml .
# Download everything `package` needs into this layer, by packaging an empty source tree. The layer is what CI keeps
# (the gha cache does not export cache mounts). The mount only seeds it on a builder that has built before, so a
# pom.xml change there fetches just the new artifacts. It is filled even when the build fails, to keep what arrived
# before an error such as a 429.
RUN --mount=type=cache,id=waitlist-m2,target=/m2cache,sharing=locked \
    mkdir -p /root/.m2/repository src/main/java \
    && cp -a /m2cache/. /root/.m2/repository/ \
    && { mvn -q -B -DskipTests package; status=$?; cp -a /root/.m2/repository/. /m2cache/; [ "$status" -eq 0 ]; } \
    && rm -rf src target
COPY src ./src
RUN mvn -q -B -DskipTests package

# Named for release.yml, which never takes this stage from the layer cache: a cached upgrade layer misses newer fixes.
FROM eclipse-temurin:21-jre AS runtime
# Pick up OS security fixes the base image has not rebuilt yet (the Trivy gate failed on a HIGH glibc CVE with a fix available).
RUN apt-get update \
    && apt-get -y --no-install-recommends upgrade \
    && rm -rf /var/lib/apt/lists/*
# The base image's Pebble service manager is unused (the entrypoint execs java) and ships a Go stdlib with HIGH CVEs.
RUN rm -f /usr/bin/pebble
RUN useradd --system --uid 10001 --no-create-home waitlist
WORKDIR /app
COPY --from=build /build/target/course-waitlist.jar app.jar
COPY --from=build /build/opentelemetry-javaagent.jar opentelemetry-javaagent.jar
COPY --from=build /build/VERSION.clean VERSION
COPY --from=build --chmod=0555 /build/entrypoint.sh entrypoint.sh
ENV PORT=8080 BIND_ADDRESS=0.0.0.0
# Telemetry defaults, used only when OTEL_EXPORTER_OTLP_ENDPOINT is set (docker/entrypoint.sh). Production endpoints
# should be https; OTEL_EXPORTER_OTLP_HEADERS (collector credentials) is a secret: inject it at runtime, never here.
# The agent's JDK HTTP server instrumentation is off: its spans would record the raw path (learner ids), the query,
# the user agent and the client address. The application writes its own SERVER span with closed-set attributes.
ENV OTEL_SERVICE_NAME=course-waitlist-service \
    OTEL_TRACES_EXPORTER=otlp \
    OTEL_METRICS_EXPORTER=otlp \
    OTEL_LOGS_EXPORTER=otlp \
    OTEL_INSTRUMENTATION_JAVA_HTTP_SERVER_ENABLED=false
EXPOSE 8080
USER 10001
ENTRYPOINT ["/app/entrypoint.sh"]
