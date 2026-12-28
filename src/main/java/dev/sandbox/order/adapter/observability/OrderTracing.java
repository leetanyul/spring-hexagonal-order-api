package dev.sandbox.order.adapter.observability;

import dev.sandbox.order.application.port.out.OrderMetrics;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongGauge;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.net.URI;
import java.time.Duration;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public final class OrderTracing implements AutoCloseable, OrderMetrics {
  private static final Logger LOG = LoggerFactory.getLogger(OrderTracing.class);

  private record Providers(SdkTracerProvider traces, SdkMeterProvider meters) {}

  private final Providers provider;
  private final LongCounter stock;
  private final LongCounter failures;
  private final LongGauge waiting;
  private final DoubleHistogram latency;
  private final Tracer tracer;

  public OrderTracing(Environment config) {
    provider = configure(config);
    TracerProvider source = provider == null ? TracerProvider.noop() : provider.traces();
    MeterProvider meters = provider == null ? MeterProvider.noop() : provider.meters();
    var meter = meters.get("dev.sandbox.order");
    stock = meter.counterBuilder("orders.stock").build();
    failures = meter.counterBuilder("orders.recovery.failures").build();
    waiting = meter.gaugeBuilder("orders.recovery.due").ofLongs().build();
    latency = meter.histogramBuilder("orders.payment.duration").setUnit("ms").build();
    tracer = source.get("dev.sandbox.order");
  }

  public void stock(Stock event) {
    stock.add(1, Attributes.of(AttributeKey.stringKey("outcome"), event.name()));
  }

  public void failure(Stage stage) {
    failures.add(1, Attributes.of(AttributeKey.stringKey("stage"), stage.name()));
  }

  public void backlog(long count) {
    waiting.set(count);
  }

  public void paymentTime(String operation, long nanos) {
    latency.record(
        nanos / 1_000_000.0, Attributes.of(AttributeKey.stringKey("operation"), operation));
  }

  private static Providers configure(Environment config) {
    if (!"true".equalsIgnoreCase(config.getProperty("orders.apm.enabled"))) return null;
    try {
      var endpoint = URI.create(config.getRequiredProperty("orders.apm.server-url"));
      String token = config.getProperty("orders.apm.secret-token", "");
      String apiKey = config.getProperty("orders.apm.api-key", "");
      double rate = Double.parseDouble(config.getProperty("orders.apm.sample-rate", "1"));
      if (endpoint.getHost() == null
          || !Set.of("http", "https").contains(endpoint.getScheme())
          || !Set.of("", "/").contains(endpoint.getRawPath())
          || endpoint.getUserInfo() != null
          || endpoint.getRawQuery() != null
          || endpoint.getRawFragment() != null
          || (!token.isBlank() && !apiKey.isBlank())
          || !Double.isFinite(rate)
          || rate < 0
          || rate > 1) {
        throw new IllegalArgumentException();
      }
      if ((!apiKey.isBlank() || !token.isBlank())
          && !"https".equals(endpoint.getScheme())
          && !Set.of("127.0.0.1", "[::1]").contains(endpoint.getHost())) {
        throw new IllegalArgumentException();
      }
      var exporter =
          OtlpHttpSpanExporter.builder()
              .setEndpoint(endpoint.resolve("/v1/traces").toString())
              .setConnectTimeout(Duration.ofSeconds(2))
              .setTimeout(Duration.ofSeconds(3));
      var metrics =
          OtlpHttpMetricExporter.builder()
              // APM Server 8.15에서 누적 히스토그램이 누락되므로 지연 시간만 구간별로 내보낸다.
              .setAggregationTemporalitySelector(
                  type ->
                      type == InstrumentType.HISTOGRAM
                          ? AggregationTemporality.DELTA
                          : AggregationTemporality.CUMULATIVE)
              .setEndpoint(endpoint.resolve("/v1/metrics").toString())
              .setConnectTimeout(Duration.ofSeconds(2))
              .setTimeout(Duration.ofSeconds(3));
      if (!token.isBlank() || !apiKey.isBlank()) {
        var authorization = token.isBlank() ? "ApiKey " + apiKey : "Bearer " + token;
        exporter.addHeader("Authorization", authorization);
        metrics.addHeader("Authorization", authorization);
      }
      var resource =
          Resource.create(
              Attributes.builder()
                  .put("service.name", config.getRequiredProperty("orders.apm.service-name"))
                  .put("service.version", config.getRequiredProperty("orders.apm.service-version"))
                  .put(
                      "deployment.environment",
                      config.getRequiredProperty("orders.apm.environment"))
                  .put("telemetry.sdk.language", "java")
                  .put("telemetry.sdk.name", "opentelemetry")
                  .build());
      // 요청 스레드에서는 유한 큐에 추가만 한다. 수집기가 정지해도 주문 처리는 계속된다.
      var batch =
          BatchSpanProcessor.builder(exporter.build())
              .setMaxQueueSize(2048)
              .setMaxExportBatchSize(256)
              .setScheduleDelay(Duration.ofSeconds(1))
              .setExporterTimeout(Duration.ofSeconds(4))
              .build();
      var reader =
          PeriodicMetricReader.builder(metrics.build()).setInterval(Duration.ofSeconds(5)).build();
      var meters =
          SdkMeterProvider.builder().setResource(resource).registerMetricReader(reader).build();
      var traces =
          SdkTracerProvider.builder()
              .setResource(resource)
              .setSampler(Sampler.traceIdRatioBased(rate))
              .addSpanProcessor(batch)
              .build();
      return new Providers(traces, meters);
    } catch (RuntimeException invalid) {
      LOG.warn("Invalid APM configuration. Trace export disabled.");
      return null;
    }
  }

  public Span request(String method) {
    return tracer
        .spanBuilder("HTTP")
        .setNoParent()
        .setSpanKind(SpanKind.SERVER)
        .setAttribute("http.method", method)
        .startSpan();
  }

  public Span payment(String operation, int attempt) {
    if (!Span.current().isRecording()) return Span.getInvalid();
    return tracer
        .spanBuilder("mock-pg " + operation)
        .setSpanKind(SpanKind.CLIENT)
        // 외부 PG의 계약을 프로세스 내부에서 모의한다. 실제 네트워크 프로토콜은 사용하지 않는다.
        .setAttribute("rpc.system", "mock")
        .setAttribute("rpc.service", "mock-pg")
        .setAttribute("rpc.method", operation)
        .setAttribute("peer.service", "mock-pg")
        .setAttribute("payment.attempt", attempt)
        .startSpan();
  }

  Span database(String name) {
    return tracer
        .spanBuilder(name)
        .setSpanKind(SpanKind.CLIENT)
        .setAttribute("db.system", "postgresql")
        .startSpan();
  }

  public static void error(Throwable error) {
    // 예외 메시지와 스택에는 SQL 인자, 요청 값, 접속 정보가 포함될 수 있다.
    String type = error.getClass().getName();
    Span.current()
        .setStatus(StatusCode.ERROR)
        .addEvent(
            "exception",
            Attributes.builder()
                .put("exception.type", type)
                .put("exception.message", "Request processing failed")
                .build());
  }

  @Override
  public void close() {
    if (provider != null) {
      provider.traces().close();
      provider.meters().close();
    }
  }
}
