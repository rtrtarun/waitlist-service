package com.assessment.waitlist.observability;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.ExemplarData;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.PointData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Test support (H2-03): a {@link Telemetry} over an in-memory OpenTelemetry SDK (W3C trace context propagation, spans
 * exported synchronously on end, metrics read on demand), plus readers for what it recorded. Never global: each test
 * builds its own, so nothing leaks between tests.
 */
public final class TestTelemetry implements AutoCloseable {
    public final InMemorySpanExporter spans = InMemorySpanExporter.create();
    public final InMemoryMetricReader metrics = InMemoryMetricReader.create();
    public final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build())
            .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(metrics).build())
            .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
            .build();
    public final Telemetry telemetry = new Telemetry(sdk);

    /** Every metric collected now (cumulative since the start). */
    public Collection<MetricData> collect() {
        return metrics.collectAllMetrics();
    }

    public Optional<MetricData> metric(String name) {
        return collect().stream().filter(m -> m.getName().equals(name)).findFirst();
    }

    /** The value of counter {@code name} for exactly {@code attributes}; 0 when nothing was recorded for them. */
    public long sum(String name, Attributes attributes) {
        return metric(name).map(m -> m.getLongSumData().getPoints().stream()
                .filter(p -> p.getAttributes().equals(attributes))
                .mapToLong(LongPointData::getValue).sum()).orElse(0L);
    }

    /** The histogram points of {@code name} (empty when nothing was recorded). */
    public List<HistogramPointData> histogram(String name) {
        return metric(name).map(m -> List.copyOf(m.getHistogramData().getPoints())).orElse(List.of());
    }

    /** The finished spans of one kind, in end order. */
    public List<SpanData> finished(SpanKind kind) {
        return spans.getFinishedSpanItems().stream().filter(s -> s.getKind() == kind).toList();
    }

    /**
     * Waits (at most 5 s) until {@code count} SERVER spans have ended. A request's span ends, and its duration is
     * recorded, just after the response is written, so the client can see the response first.
     */
    public List<SpanData> awaitServerSpans(int count) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (finished(SpanKind.SERVER).size() < count && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        return finished(SpanKind.SERVER);
    }

    /**
     * Every string in everything recorded: span names, attribute keys and values (spans, events, links, resource),
     * status descriptions, trace state, and metric names, descriptions, units, point and exemplar attributes. Tests
     * assert that no learner id, subject, token, path or query value appears anywhere in it.
     */
    public String everything() {
        StringBuilder out = new StringBuilder();
        for (SpanData s : spans.getFinishedSpanItems()) {
            out.append(s.getName()).append('\n');
            append(out, s.getAttributes());
            append(out, s.getResource().getAttributes());
            out.append(s.getStatus().getDescription()).append('\n');
            out.append(s.getSpanContext().getTraceState().asMap()).append('\n');
            for (EventData e : s.getEvents()) {
                out.append(e.getName()).append('\n');
                append(out, e.getAttributes());
            }
            for (LinkData l : s.getLinks()) {
                append(out, l.getAttributes());
            }
        }
        for (MetricData m : collect()) {
            out.append(m.getName()).append(' ').append(m.getDescription()).append(' ').append(m.getUnit()).append('\n');
            append(out, m.getResource().getAttributes());
            List<PointData> points = new ArrayList<>(m.getData().getPoints());
            for (PointData p : points) {
                append(out, p.getAttributes());
                for (ExemplarData x : p.getExemplars()) {
                    append(out, x.getFilteredAttributes());
                }
            }
        }
        return out.toString();
    }

    private static void append(StringBuilder out, Attributes attributes) {
        attributes.forEach((k, v) -> out.append(k.getKey()).append('=').append(v).append('\n'));
    }

    @Override
    public void close() {
        sdk.close();
    }
}
