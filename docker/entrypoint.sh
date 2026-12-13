#!/bin/sh
# Container entrypoint (H2-03). Telemetry is opt-in:
# - OTEL_EXPORTER_OTLP_ENDPOINT unset or empty: the JVM starts exactly as before, without the OpenTelemetry agent,
#   and nothing is exported.
# - OTEL_EXPORTER_OTLP_ENDPOINT set: the agent is attached and ships logs, metrics and traces over OTLP. It is
#   configured only through the standard OTEL_* variables; service.version is added from the image's VERSION file.
#   OTEL_SDK_DISABLED=true keeps the agent attached but exports nothing.
# Exporting never blocks requests or startup: the agent exports on background threads with bounded queues and
# rate-limits its own failure messages, which go to standard error (the JSON application log stays on standard output).
set -eu

if [ -n "${OTEL_EXPORTER_OTLP_ENDPOINT:-}" ]; then
    version="$(cat /app/VERSION)"
    OTEL_RESOURCE_ATTRIBUTES="service.version=${version}${OTEL_RESOURCE_ATTRIBUTES:+,${OTEL_RESOURCE_ATTRIBUTES}}"
    export OTEL_RESOURCE_ATTRIBUTES
    exec java -javaagent:/app/opentelemetry-javaagent.jar -XX:MaxRAMPercentage=75 -jar /app/app.jar
fi
exec java -XX:MaxRAMPercentage=75 -jar /app/app.jar
