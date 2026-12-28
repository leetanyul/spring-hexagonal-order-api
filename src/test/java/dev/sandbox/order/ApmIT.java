package dev.sandbox.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doThrow;

import com.sun.net.httpserver.HttpServer;
import dev.sandbox.order.adapter.observability.OrderTracing;
import dev.sandbox.order.adapter.persistence.PostgresStore;
import dev.sandbox.order.application.OrderService;
import dev.sandbox.order.application.port.in.Checkout;
import dev.sandbox.order.application.port.out.Accounts;
import dev.sandbox.order.application.port.out.Gateway;
import dev.sandbox.order.application.port.out.OrderMetrics;
import dev.sandbox.order.domain.Identity;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:postgresql://127.0.0.1:${TEST_PG_PORT:25481}/sandbox_order_test",
      "spring.datasource.username=${TEST_DB_USER:sandbox}",
      "spring.datasource.password=${TEST_DB_PASSWORD:}",
      "spring.data.redis.host=127.0.0.1",
      "spring.data.redis.port=${TEST_REDIS_PORT:26381}",
      "spring.data.redis.password=",
      "orders.demo-enabled=false",
      "orders.mock-failures=true",
      "orders.recovery-delay=3600000",
      "logging.level.root=WARN",
      "logging.level.dev.sandbox.order.adapter.web.TraceFilter=INFO",
      "orders.apm.enabled=true",
      "orders.apm.service-name=spring-hexagonal-order-api",
      "orders.apm.environment=local",
      "orders.apm.service-version=integration",
      "orders.apm.api-key=",
      "orders.apm.sample-rate=1"
    })
@ExtendWith(OutputCaptureExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApmIT {
  private static final String SECRET = UUID.randomUUID().toString();
  private static final List<ExportTraceServiceRequest> batches = new CopyOnWriteArrayList<>();
  private static final AtomicBoolean validHeaders = new AtomicBoolean(true);
  private static HttpServer receiver;
  private static final List<ExportMetricsServiceRequest> metrics = new CopyOnWriteArrayList<>();
  @Autowired OrderTracing telemetry;
  @Autowired JdbcTemplate jdbc;
  @LocalServerPort int port;
  @Autowired ObjectMapper json;
  @Autowired Accounts accounts;
  @Autowired Checkout checkout;
  @MockitoSpyBean PostgresStore store;
  private final HttpClient client = HttpClient.newHttpClient();
  private final String marker = UUID.randomUUID().toString();
  private final List<String> requestKeys = new ArrayList<>();
  private String product;
  private String access;
  private String refresh;

  @DynamicPropertySource
  static void local(DynamicPropertyRegistry registry) throws IOException {
    String prefix = "order:apm-test:" + UUID.randomUUID() + ":";
    String signing = UUID.randomUUID().toString();
    registry.add("orders.redis-prefix", () -> prefix);
    registry.add("orders.jwt-secret", () -> signing);
    receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    receiver.createContext(
        "/v1/traces",
        exchange -> {
          try (exchange) {
            if (!("Bearer " + SECRET).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                || !"POST".equals(exchange.getRequestMethod())) validHeaders.set(false);
            batches.add(ExportTraceServiceRequest.parseFrom(exchange.getRequestBody()));
            exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
            exchange.sendResponseHeaders(200, -1);
          }
        });
    receiver.createContext(
        "/v1/metrics",
        exchange -> {
          try (exchange) {
            if (!"POST".equals(exchange.getRequestMethod())) validHeaders.set(false);
            metrics.add(ExportMetricsServiceRequest.parseFrom(exchange.getRequestBody()));
            exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
            exchange.sendResponseHeaders(200, -1);
          }
        });
    receiver.start();
    registry.add(
        "orders.apm.server-url", () -> "http://127.0.0.1:" + receiver.getAddress().getPort());
    registry.add("orders.apm.secret-token", () -> SECRET);
  }

  @BeforeAll
  void prepare() throws Exception {
    var actor = new Identity(UUID.randomUUID(), Identity.Role.ADMIN);
    String email = marker + "@example.test";
    accounts.create(email, actor, accounts.hash(marker));
    product = checkout.add(actor, marker, 300, 6).id().toString();
    var login = request("/sessions", Map.of("email", email, "password", marker), 200);
    access = login.body().get("accessToken").asText();
    refresh = login.body().get("refreshToken").asText();
  }

  @AfterAll
  static void close() {
    if (receiver != null) receiver.stop(0);
  }

  private record Response(String trace, JsonNode body) {}

  private Response request(String path, Object body, int status) throws Exception {
    var request =
        HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/v1" + path + "?private=" + marker))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .header("Cookie", "session=" + marker)
            .header("X-Customer", marker);
    if (access != null) request.header("Authorization", "Bearer " + access);
    if (body != null)
      request.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    if (path.equals("/orders")) {
      String key = UUID.randomUUID().toString();
      requestKeys.add(key);
      request.header("Idempotency-Key", key);
    }
    var result = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    assertThat(result.statusCode()).isEqualTo(status);
    String trace = result.headers().firstValue("X-Trace-Id").orElseThrow();
    assertThat(trace).matches("[0-9a-f]{32}");
    var data = json.readTree(result.body());
    if (status >= 400) assertThat(data.get("traceId").asText()).isEqualTo(trace);
    return new Response(trace, data);
  }

  private List<Span> spans(String trace) {
    return batches.stream()
        .flatMap(batch -> batch.getResourceSpansList().stream())
        .flatMap(resource -> resource.getScopeSpansList().stream())
        .flatMap(scope -> scope.getSpansList().stream())
        .filter(span -> HexFormat.of().formatHex(span.getTraceId().toByteArray()).equals(trace))
        .toList();
  }

  private Span root(String trace) {
    await()
        .atMost(Duration.ofSeconds(12))
        .until(
            () ->
                spans(trace).stream().anyMatch(s -> s.getKind() == Span.SpanKind.SPAN_KIND_SERVER));
    var roots = spans(trace).stream().filter(s -> s.getParentSpanId().isEmpty()).toList();
    assertThat(roots.size()).isOne();
    return roots.get(0);
  }

  private String attribute(Span span, String name) {
    return span.getAttributesList().stream()
        .filter(a -> name.equals(a.getKey()))
        .findFirst()
        .orElseThrow()
        .getValue()
        .getStringValue();
  }

  @Test
  @Order(1)
  void linksRequestStockGatewayAndSettlement() throws Exception {
    var response = request("/orders", Map.of("productId", product, "quantity", 1), 201);
    String trace = response.trace();
    var server = root(trace);
    assertThat(server.getName()).isEqualTo("POST /api/v1/orders");
    assertThat(attribute(server, "order.state")).isEqualTo("PAID");
    var all = spans(trace);
    assertThat(all.stream().map(Span::getName))
        .contains(
            "UPDATE products reserve",
            "INSERT orders",
            "mock-pg CHARGE",
            "INSERT payments",
            "UPDATE orders");
    var pg = all.stream().filter(s -> s.getName().startsWith("mock-pg")).findFirst().orElseThrow();
    assertThat(pg.getParentSpanId()).isEqualTo(server.getSpanId());
    assertThat(pg.getKind()).isEqualTo(Span.SpanKind.SPAN_KIND_CLIENT);
    assertThat(attribute(pg, "payment.outcome")).isEqualTo("SUCCESS");
    assertThat(attribute(pg, "rpc.system")).isEqualTo("mock");
    assertThat(attribute(pg, "rpc.service")).isEqualTo("mock-pg");
    var ledger =
        all.stream().filter(s -> "INSERT payments".equals(s.getName())).findFirst().orElseThrow();
    assertThat(ledger.getParentSpanId()).isEqualTo(pg.getSpanId());
    assertThat(attribute(ledger, "db.system")).isEqualTo("postgresql");
    assertThat(ledger.getEndTimeUnixNano()).isGreaterThan(ledger.getStartTimeUnixNano());
    assertThat(validHeaders.get()).isTrue();
  }

  @Test
  @Order(2)
  void rejectionIsNotAnException() throws Exception {
    var result =
        request("/orders", Map.of("productId", product, "quantity", 1, "scenario", "DECLINE"), 422);
    Span server = root(result.trace());
    assertThat(attribute(server, "order.state")).isEqualTo("DECLINED");
    assertThat(spans(result.trace()).stream().map(Span::getName))
        .contains("UPDATE products release");
    assertThat(
            spans(result.trace()).stream()
                .noneMatch(s -> s.getStatus().getCode() == Status.StatusCode.STATUS_CODE_ERROR))
        .isTrue();
    assertThat(server.getEventsCount()).isZero();
  }

  @Test
  @Order(3)
  void errorAndLogsExposeOnlySafeMetadata(CapturedOutput output) throws Exception {
    UUID missing = UUID.randomUUID();
    doThrow(new ArithmeticException(marker)).when(store).product(missing);
    var response = request("/products/" + missing, null, 500);
    Span error = root(response.trace());
    assertThat(error.getName()).isEqualTo("GET /api/v1/products/{id}");
    assertThat(error.getStatus().getCode()).isEqualTo(Status.StatusCode.STATUS_CODE_ERROR);
    assertThat(error.getEvents(0).getName()).isEqualTo("exception");
    String payload = batches.toString();
    assertThat(payload.contains("spring-hexagonal-order-api")).isTrue();
    assertThat(payload.contains("deployment.environment")).isTrue();
    assertThat(output.getAll().contains(response.trace())).isTrue();
    assertThat(output.getAll().contains("trace.id")).isTrue();
    for (String key : requestKeys) {
      assertThat(payload.contains(key) || output.getAll().contains(key))
          .as("request key leaked")
          .isFalse();
    }
    for (String value :
        List.of(
            SECRET,
            marker,
            missing.toString(),
            access,
            refresh,
            product,
            "Authorization",
            "Cookie",
            "password_hash",
            "db.statement",
            "db.query.text",
            "stock=stock",
            "@example.test")) {
      assertThat(payload.contains(value) || output.getAll().contains(value))
          .as("sensitive metadata present")
          .isFalse();
    }
  }

  @Test
  @Order(4)
  void storageFailureHasAnExceptionEvent() throws Exception {
    UUID missing = UUID.randomUUID();
    doThrow(new org.springframework.dao.DataAccessResourceFailureException(marker))
        .when(store)
        .product(missing);
    Span error = root(request("/products/" + missing, null, 503).trace());
    assertThat(error.getStatus().getCode()).isEqualTo(Status.StatusCode.STATUS_CODE_ERROR);
    assertThat(error.getEvents(0).getName()).isEqualTo("exception");
    assertThat(error.toString().contains(marker)).isFalse();
  }

  @Test
  @Order(5)
  void lostResponseReusesTheLedger() throws Exception {
    int before = store.product(UUID.fromString(product)).stock();
    var result =
        request(
            "/orders",
            Map.of("productId", product, "quantity", 1, "scenario", "TIMEOUT_AFTER_COMMIT"),
            201);
    assertThat(attribute(root(result.trace()), "order.state")).isEqualTo("PAID");
    var attempts =
        spans(result.trace()).stream().filter(s -> "mock-pg CHARGE".equals(s.getName())).toList();
    assertThat(attempts.stream().map(s -> attribute(s, "payment.outcome")))
        .containsExactlyInAnyOrder("UNKNOWN", "SUCCESS");
    assertThat(attempts.stream().map(Span::getParentSpanId).distinct()).hasSize(1);
    assertThat(store.product(UUID.fromString(product)).stock()).isEqualTo(before - 1);
  }

  @Test
  @Order(6)
  void sendsBoundedOperationalMetricsWithoutIdentifiers() throws Exception {
    request("/orders", Map.of("productId", product, "quantity", 1000), 409);
    var actor = new Identity(UUID.randomUUID(), Identity.Role.ADMIN);
    var fixture = UUID.randomUUID().toString();
    accounts.create(fixture + "@example.test", actor, accounts.hash(fixture));
    var item = checkout.add(actor, "metric", 42, 1);
    var worker = new OrderService(store, (o, i) -> Gateway.Outcome.UNKNOWN, telemetry);
    var pending =
        worker
            .place(
                actor,
                new dev.sandbox.order.domain.Order.Request(
                    item.id(),
                    1,
                    UUID.randomUUID(),
                    true,
                    dev.sandbox.order.domain.Order.Scenario.SUCCESS))
            .order();
    jdbc.update("update orders set next_recovery_at=now() where id=?", pending.id());
    worker.recover();
    telemetry.stock(OrderMetrics.Stock.CONFLICT);
    var deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (System.nanoTime() < deadline && !metrics.toString().contains("RECOVERY"))
      Thread.sleep(100);
    assertThat(
            metrics.toString().contains(marker)
                || metrics.toString().contains(product)
                || metrics.toString().contains(fixture)
                || metrics.toString().contains(pending.id().toString()))
        .isFalse();
    assertThat(metrics.toString())
        .contains(
            "orders.stock",
            "RESERVED",
            "SOLD_OUT",
            "CONFLICT",
            "orders.payment.duration",
            "orders.recovery.due",
            "orders.recovery.failures",
            "RECOVERY");
    var histograms =
        metrics.stream()
            .flatMap(batch -> batch.getResourceMetricsList().stream())
            .flatMap(resource -> resource.getScopeMetricsList().stream())
            .flatMap(scope -> scope.getMetricsList().stream())
            .filter(m -> m.hasHistogram())
            .map(m -> m.getHistogram().getAggregationTemporality())
            .toList();
    assertThat(histograms)
        .isNotEmpty()
        .containsOnly(AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA);
    var names =
        metrics.stream()
            .flatMap(batch -> batch.getResourceMetricsList().stream())
            .flatMap(resource -> resource.getScopeMetricsList().stream())
            .flatMap(scope -> scope.getMetricsList().stream())
            .map(m -> m.getName())
            .distinct()
            .toList();
    assertThat(names)
        .containsExactlyInAnyOrder(
            "orders.stock",
            "orders.payment.duration",
            "orders.recovery.due",
            "orders.recovery.failures");
    jdbc.update("update orders set next_recovery_at=now() where id=?", pending.id());
    checkout.recover();
  }

  @Test
  @Order(7)
  void collectorUnavailableDoesNotBlockCheckout() throws Exception {
    receiver.stop(0);
    receiver = null;
    var paid = request("/orders", Map.of("productId", product, "quantity", 1), 201);
    assertThat(paid.body().get("state").asText()).isEqualTo("PAID");
    var accepted =
        request(
            "/orders", Map.of("productId", product, "quantity", 1, "scenario", "RETRY_ONCE"), 201);
    assertThat(accepted.body().get("state").asText()).isEqualTo("PAID");
  }
}
