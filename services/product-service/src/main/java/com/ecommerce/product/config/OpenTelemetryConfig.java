package com.ecommerce.product.config;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.semconv.resource.attributes.ResourceAttributes;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * OpenTelemetry configuration for the Product Service.
 *
 * <p>Architecture:
 * <pre>
 *   Spring Boot Service
 *       │
 *   Micrometer Tracing (auto-configured by Spring Boot 3.5)
 *       │ micrometer-tracing-bridge-otel
 *       ▼
 *   OpenTelemetry SDK
 *       │
 *   OTLP HTTP Exporter ──► OpenTelemetry Collector (port 4318)
 *       │                       │
 *       │                   ┌───┴──────┬──────────┐
 *       │                Jaeger    Prometheus     Loki
 *       │               (traces)   (metrics)    (logs)
 *       │
 *   SLF4J OTel Log Appender ──► OTel Collector (logs pipeline)
 * </pre>
 *
 * <p>Signal export:
 * <ul>
 *   <li>Traces  – every HTTP request, Kafka publish/consume, DB query (auto-instrumented)</li>
 *   <li>Metrics – JVM, HTTP, cache, Kafka, DB pool metrics via Micrometer</li>
 *   <li>Logs   – all SLF4J log records correlated with trace/span IDs</li>
 * </ul>
 *
 * <p>Enabled via {@code management.tracing.enabled=true} (Spring Boot default in 3.5).
 * Disabled in tests via {@code otel.sdk.disabled=true} property.
 */
@Slf4j
@Configuration
@ConditionalOnProperty(name = "otel.sdk.disabled", havingValue = "false", matchIfMissing = true)
public class OpenTelemetryConfig {

    @Value("${spring.application.name:unknown-service}")
    private String serviceName;

    @Value("${spring.application.version:2.0.0}")
    private String serviceVersion;

    @Value("${otel.exporter.otlp.endpoint:http://otel-collector:4318}")
    private String otlpEndpoint;

    @Value("${otel.exporter.otlp.timeout:10000}")
    private long timeoutMs;

    /**
     * OTel {@link Resource} – metadata attached to every piece of telemetry.
     * Maps to the "resource" concept in OpenTelemetry spec.
     */
    @Bean
    public Resource otelResource() {
        return Resource.getDefault().merge(
            Resource.create(Attributes.builder()
                .put(ResourceAttributes.SERVICE_NAME,      serviceName)
                .put(ResourceAttributes.SERVICE_VERSION,   serviceVersion)
                .put(ResourceAttributes.SERVICE_NAMESPACE, "ecommerce")
                .put(ResourceAttributes.DEPLOYMENT_ENVIRONMENT, System.getenv()
                    .getOrDefault("SPRING_PROFILES_ACTIVE", "dev"))
                .build()));
    }

    /**
     * OTLP HTTP span exporter – sends traces to OTel Collector.
     * BatchSpanProcessor buffers spans and exports in bulk for efficiency.
     */
    @Bean
    public SdkTracerProvider sdkTracerProvider(Resource otelResource) {
        OtlpHttpSpanExporter spanExporter = OtlpHttpSpanExporter.builder()
            .setEndpoint(otlpEndpoint + "/v1/traces")
            .setTimeout(Duration.ofMillis(timeoutMs))
            .build();

        return SdkTracerProvider.builder()
            .setResource(otelResource)
            .addSpanProcessor(BatchSpanProcessor.builder(spanExporter)
                .setScheduleDelay(Duration.ofSeconds(5))
                .setMaxExportBatchSize(512)
                .setExporterTimeout(Duration.ofSeconds(30))
                .build())
            .build();
    }

    /**
     * OTLP HTTP metric exporter – sends metrics to OTel Collector every 60s.
     * Metrics are also exposed on /actuator/prometheus for direct Prometheus scraping.
     */
    @Bean
    public SdkMeterProvider sdkMeterProvider(Resource otelResource) {
        OtlpHttpMetricExporter metricExporter = OtlpHttpMetricExporter.builder()
            .setEndpoint(otlpEndpoint + "/v1/metrics")
            .setTimeout(Duration.ofMillis(timeoutMs))
            .build();

        return SdkMeterProvider.builder()
            .setResource(otelResource)
            .registerMetricReader(
                PeriodicMetricReader.builder(metricExporter)
                    .setInterval(Duration.ofSeconds(60))
                    .build())
            .build();
    }

    /**
     * OTLP HTTP log exporter – sends SLF4J log records to OTel Collector.
     * Log records are correlated with traces via traceId/spanId injected by the bridge.
     */
    @Bean
    public SdkLoggerProvider sdkLoggerProvider(Resource otelResource) {
        OtlpHttpLogRecordExporter logExporter = OtlpHttpLogRecordExporter.builder()
            .setEndpoint(otlpEndpoint + "/v1/logs")
            .setTimeout(Duration.ofMillis(timeoutMs))
            .build();

        return SdkLoggerProvider.builder()
            .setResource(otelResource)
            .addLogRecordProcessor(BatchLogRecordProcessor.builder(logExporter)
                .setScheduleDelay(Duration.ofSeconds(2))
                .setMaxExportBatchSize(256)
                .build())
            .build();
    }

    /**
     * OpenTelemetry SDK bean – wires all signal providers together.
     * Spring Boot's Micrometer Tracing bridge picks this up automatically
     * because it is registered as the global OTel instance.
     */
    @Bean
    public OpenTelemetry openTelemetry(SdkTracerProvider tracerProvider,
                                        SdkMeterProvider meterProvider,
                                        SdkLoggerProvider loggerProvider) {
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(tracerProvider)
            .setMeterProvider(meterProvider)
            .setLoggerProvider(loggerProvider)
            .setPropagators(ContextPropagators.create(
                W3CTraceContextPropagator.getInstance()))   // W3C trace context headers
            .buildAndRegisterGlobal();

        log.info("OpenTelemetry SDK initialised – exporting to {}", otlpEndpoint);
        return sdk;
    }
}
