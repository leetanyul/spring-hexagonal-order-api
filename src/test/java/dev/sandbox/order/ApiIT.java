package dev.sandbox.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.sandbox.order.adapter.persistence.PostgresStore;
import dev.sandbox.order.application.OrderService;
import dev.sandbox.order.application.port.in.Checkout;
import dev.sandbox.order.application.port.out.Accounts;
import dev.sandbox.order.application.port.out.Gateway;
import dev.sandbox.order.application.port.out.OrderMetrics;
import dev.sandbox.order.application.port.out.Store;
import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Identity;
import dev.sandbox.order.domain.Order;
import jakarta.persistence.EntityManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.IntStream;
import net.ttddyy.dsproxy.support.ProxyDataSourceBuilder;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:postgresql://127.0.0.1:${TEST_PG_PORT:25481}/sandbox_order_test",
      "spring.datasource.username=${TEST_DB_USER:sandbox}",
      "spring.datasource.password=${TEST_DB_PASSWORD:}",
      "spring.data.redis.host=127.0.0.1",
      "spring.data.redis.port=${TEST_REDIS_PORT:26381}",
      "spring.data.redis.password=",
      "orders.apm.enabled=false",
      "orders.demo-enabled=false",
      "orders.mock-failures=true",
      "orders.recovery-delay=3600000",
      "logging.level.root=WARN"
    })
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiIT {
  @LocalServerPort int port;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired Accounts accounts;
  @Autowired Store store;
  @Autowired Checkout checkout;
  @Autowired Gateway gateway;
  private final HttpClient http =
      HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
  private final String password = UUID.randomUUID().toString();
  private String admin;
  private String buyer;
  private Identity actor;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    String prefix = "order:test:" + UUID.randomUUID() + ":";
    String key = UUID.randomUUID().toString();
    registry.add("orders.redis-prefix", () -> prefix);
    registry.add("orders.jwt-secret", () -> key);
  }

  @BeforeAll
  void prepare() throws Exception {
    String email = mail();
    actor = new Identity(UUID.randomUUID(), Identity.Role.ADMIN);
    accounts.create(email, actor, accounts.hash(password));
    admin = login(email).path("accessToken").asText();
    buyer = newUser().path("accessToken").asText();
  }

  private String mail() {
    return UUID.randomUUID() + "@example.test";
  }

  private JsonNode newUser() throws Exception {
    String email = mail();
    call(201, "POST", "/users", null, credentials(email), null);
    return login(email);
  }

  private Map<String, String> credentials(String email) {
    return Map.of("email", email, "password", password);
  }

  private JsonNode login(String email) throws Exception {
    return call(200, "POST", "/sessions", null, credentials(email), null);
  }

  private JsonNode call(
      int expected, String method, String path, String token, Object body, String key)
      throws Exception {
    var req =
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:"
                        + port
                        + (path.startsWith("/actuator")
                                || path.startsWith("/swagger")
                                || path.startsWith("/v3")
                            ? ""
                            : "/api/v1")
                        + path))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json");
    if (token != null) req.header("Authorization", "Bearer " + token);
    if (key != null) req.header("Idempotency-Key", key);
    req.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    var response = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
    if (expected != 0)
      assertThat(response.statusCode()).as(method + " " + path).isEqualTo(expected);
    if (path.startsWith("/swagger") || response.statusCode() == 204) return null;
    var data = json.readTree(response.body());
    if (response.statusCode() >= 400) {
      assertThat(response.headers().firstValue("Content-Type").orElse(""))
          .startsWith("application/problem+json");
      assertThat(data.path("traceId").asText())
          .isNotBlank()
          .isEqualTo(response.headers().firstValue("X-Trace-Id").orElse(""));
      assertThat(data.path("code").asText()).isNotBlank();
      assertThat(response.body()).doesNotContain(password);
    }
    return data;
  }

  private String product(int stock) throws Exception {
    return call(
            201,
            "POST",
            "/products",
            admin,
            Map.of("name", "sample", "unitPrice", 2000, "stock", stock),
            null)
        .path("id")
        .asText();
  }

  private int stock(String product) throws Exception {
    return call(200, "GET", "/products/" + product, buyer, null, null).path("stock").asInt();
  }

  private JsonNode place(int expected, String product, String key, boolean autoPay, String scenario)
      throws Exception {
    return call(
        expected,
        "POST",
        "/orders",
        buyer,
        Map.of("productId", product, "quantity", 1, "autoPay", autoPay, "scenario", scenario),
        key);
  }

  private String key() {
    return UUID.randomUUID().toString();
  }

  private int entries(String id) {
    return jdbc.queryForObject(
        "select count(*) from payments where order_id=?", Integer.class, UUID.fromString(id));
  }

  private List<JsonNode> race(int count, Callable<JsonNode> action) throws Exception {
    var pool = Executors.newFixedThreadPool(count);
    var start = new CountDownLatch(1);
    try {
      List<Future<JsonNode>> pending =
          IntStream.range(0, count)
              .mapToObj(
                  i ->
                      pool.submit(
                          () -> {
                            start.await();
                            return action.call();
                          }))
              .toList();
      start.countDown();
      var results = new java.util.ArrayList<JsonNode>();
      for (var item : pending) results.add(item.get());
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  private Order.Request automatic(String product) {
    return new Order.Request(
        UUID.fromString(product), 1, UUID.randomUUID(), true, Order.Scenario.SUCCESS);
  }

  @Test
  void firstFailureMustNotStarveNextOrder() throws Exception {
    String product = product(2);
    var pending = new OrderService(store, (order, attempt) -> Gateway.Outcome.UNKNOWN);
    var first = pending.place(actor, automatic(product)).order();
    var second = pending.place(actor, automatic(product)).order();
    int[] calls = {0, 0};
    var worker =
        new OrderService(
            store,
            (order, attempt) -> {
              if (order.id().equals(first.id())) {
                calls[0]++;
                throw new IllegalStateException("offline");
              }
              if (order.id().equals(second.id())) calls[1]++;
              return gateway.execute(order, attempt);
            });
    for (int round = 0; round < 3; round++) {
      jdbc.update(
          "update orders set next_recovery_at=now()-interval '2 minutes' where id=?", first.id());
      if (round == 0)
        jdbc.update(
            "update orders set next_recovery_at=now()-interval '1 minute' where id=?", second.id());
      worker.recover();
    }
    assertThat(checkout.get(actor, first.id()).recoveryAttempts()).isEqualTo(3);
    assertThat(calls).containsExactly(3, 1);
    assertThat(checkout.get(actor, second.id()).state()).isEqualTo(Order.State.PAID);
  }

  @Test
  void rejectedRefundIsFinal() throws Exception {
    String product = product(1);
    var paid = checkout.place(actor, automatic(product)).order();
    var refusal = new OrderService(store, (order, attempt) -> Gateway.Outcome.DECLINED);
    var result = refusal.act(actor, paid.id(), Order.Action.REFUND);
    assertThat(result.state().name()).isEqualTo("REFUND_DECLINED");
    assertThat(stock(product)).isZero();
  }

  @Autowired EntityManager entities;
  @Autowired TransactionTemplate transactions;

  @Test
  void stockContention() throws Exception {
    for (var mode : PostgresStore.Mode.values()) {
      var queries = new LongAdder();
      var updates = new LongAdder();
      // 측정용 프록시도 재고 갱신과 주문 저장에 같은 트랜잭션의 커넥션을 사용해야 한다.
      var transactionalSource = new TransactionAwareDataSourceProxy(jdbc.getDataSource());
      var counter =
          new JdbcTemplate(
              ProxyDataSourceBuilder.create(transactionalSource)
                  .beforeQuery(
                      (execution, statements) ->
                          statements.forEach(
                              item -> {
                                if (item.getQuery().contains("products")) {
                                  queries.increment();
                                  if (item.getQuery()
                                      .startsWith("update products set stock=stock-"))
                                    updates.increment();
                                }
                              }))
                  .build());
      var service =
          new OrderService(
              new PostgresStore(
                  transactions, entities, counter, mode, Duration.ofMinutes(30), OrderMetrics.NONE),
              gateway);
      for (int run = 0; run < 3; run++) {
        String product = product(100);
        queries.reset();
        updates.reset();
        long[] elapsed = new long[1000];
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(64);
        try {
          var jobs =
              IntStream.range(0, 1000)
                  .mapToObj(
                      i ->
                          pool.submit(
                              () -> {
                                var request = automatic(product);
                                start.await();
                                long then = System.nanoTime();
                                try {
                                  return service.place(actor, request).order().state().name();
                                } catch (Failure failure) {
                                  return failure.code().name();
                                } finally {
                                  elapsed[i] = System.nanoTime() - then;
                                }
                              }))
                  .toList();
          long then = System.nanoTime();
          start.countDown();
          var totals = new HashMap<String, Integer>();
          for (var job : jobs) totals.merge(job.get(60, TimeUnit.SECONDS), 1, Integer::sum);
          double seconds = (System.nanoTime() - then) / 1e9;
          Arrays.sort(elapsed);
          System.out.printf(
              Locale.ROOT,
              "BENCH %s run=%d sql=%d retries=%d p50=%.2f p95=%.2f p99=%.2f rps=%.1f paid=%d sold=%d%n",
              mode,
              run,
              queries.sum(),
              updates.sum() - 100,
              elapsed[499] / 1e6,
              elapsed[949] / 1e6,
              elapsed[989] / 1e6,
              1000 / seconds,
              totals.get("PAID"),
              totals.get("OUT_OF_STOCK"));
          assertThat(totals).isEqualTo(Map.of("PAID", 100, "OUT_OF_STOCK", 900));
          assertThat(stock(product)).isZero();
          assertThat(
                  jdbc.queryForObject(
                      "select count(distinct p.order_id) from orders o join payments p on p.order_id=o.id where o.product_id=? and p.operation='CHARGE' and p.outcome='SUCCESS'",
                      Integer.class,
                      UUID.fromString(product)))
              .isEqualTo(100);
        } finally {
          pool.shutdownNow();
        }
      }
    }
  }

  private void due(UUID id) {
    jdbc.update("update orders set next_recovery_at=now()-interval '1 minute' where id=?", id);
  }

  @Test
  void expiryWinsAtDeadlineAndReplaysCannotChargeOrReleaseTwice() throws Exception {
    String product = product(1);
    String requestKey = key();
    var reservation = place(201, product, requestKey, false, "SUCCESS");
    assertThat(place(200, product, requestKey, false, "SUCCESS")).isEqualTo(reservation);
    String id = reservation.path("id").asText();
    var created = Instant.parse(reservation.get("createdAt").asText());
    var expiry = Instant.parse(reservation.get("expiresAt").asText());
    assertThat(Duration.between(created, expiry)).isEqualTo(Duration.ofMinutes(30));
    jdbc.update("update orders set expires_at=clock_timestamp() where id=?", UUID.fromString(id));
    var turn = new AtomicInteger();
    var results =
        race(
            12,
            () -> {
              int index = turn.getAndIncrement() % 3;
              if (index == 0) {
                checkout.recover();
                return null;
              }
              return call(
                  409,
                  "POST",
                  "/orders/" + id + (index == 1 ? "/payments" : "/cancellations"),
                  buyer,
                  null,
                  null);
            });
    results.stream()
        .filter(Objects::nonNull)
        .forEach(r -> assertThat(r.get("code").asText()).isEqualTo("RESERVATION_EXPIRED"));
    checkout.recover();
    assertThat(place(409, product, requestKey, false, "SUCCESS").get("orderId").asText())
        .isEqualTo(id);
    assertThat(call(200, "GET", "/orders/" + id, buyer, null, null).get("state").asText())
        .isEqualTo("EXPIRED");
    assertThat(stock(product)).isOne();
    assertThat(entries(id)).isZero();
  }

  @Test
  void schedulerExpiresOnlyUnpaidReservations() throws Exception {
    String product = product(2);
    var expire = UUID.fromString(place(201, product, key(), false, "SUCCESS").get("id").asText());
    var request =
        new Order.Request(
            UUID.fromString(product), 1, UUID.randomUUID(), false, Order.Scenario.SUCCESS);
    var pending = new OrderService(store, (order, attempt) -> Gateway.Outcome.UNKNOWN);
    var reserved = pending.place(actor, request).order();
    pending.act(actor, reserved.id(), Order.Action.PAY);
    jdbc.update("update orders set expires_at=clock_timestamp() where id=?", expire);
    pending.recover();
    pending.recover();
    assertThat(checkout.get(actor, expire).state()).isEqualTo(Order.State.EXPIRED);
    var paying = checkout.get(actor, reserved.id());
    assertThat(paying.expiresAt()).isNull();
    assertThat(paying.state()).isEqualTo(Order.State.PAYING);
    assertThat(stock(product)).isOne();
    due(paying.id());
    checkout.recover();
    assertThat(checkout.get(actor, paying.id()).state()).isEqualTo(Order.State.PAID);
  }

  @Test
  void overduePaymentIsRejectedBeforeSchedulerRuns() throws Exception {
    String product = product(1);
    var id = UUID.fromString(place(201, product, key(), false, "SUCCESS").get("id").asText());
    jdbc.update("update orders set expires_at=clock_timestamp() where id=?", id);
    call(409, "POST", "/orders/" + id + "/payments", buyer, null, null);
    assertThat(stock(product)).isOne();
    assertThat(entries(id.toString())).isZero();
    assertThatThrownBy(() -> jdbc.update("update orders set next_recovery_at=now() where id=?", id))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void unknownRefundEntersReviewThenAdminReconcilesLedger() throws Exception {
    String product = product(1);
    String id = place(201, product, key(), true, "SUCCESS").get("id").asText();
    UUID orderId = UUID.fromString(id);
    var uncertain =
        new OrderService(
            store,
            (order, attempt) -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              gateway.execute(order, attempt);
              return Gateway.Outcome.UNKNOWN;
            });
    uncertain.act(actor, orderId, Order.Action.REFUND);
    for (int i = 1; i <= 5; i++) {
      due(orderId);
      uncertain.recover();
      var current = checkout.get(actor, orderId);
      assertThat(current.recoveryAttempts()).isEqualTo(i);
      if (i < 5) assertThat(current.nextRecoveryAt()).isAfter(store.now());
      else assertThat(current.nextRecoveryAt()).isNull();
    }
    assertThat(stock(product)).isZero();
    assertThat(entries(id)).isEqualTo(2);
    assertThat(
            call(202, "POST", "/orders/" + id + "/refunds", buyer, null, null)
                .path("state")
                .asText())
        .isEqualTo("REFUND_REVIEW");
    String path = "/orders/" + id + "/recovery-attempts";
    call(401, "POST", path, null, null, null);
    call(403, "POST", path, buyer, null, null);
    call(403, "GET", "/recovery-reviews", buyer, null, null);
    call(400, "GET", "/recovery-reviews?page=10001", admin, null, null);
    assertThat(call(200, "GET", "/recovery-reviews", admin, null, null).toString()).contains(id);
    var queued = call(202, "POST", path, admin, null, null);
    assertThat(queued.path("recoveryAttempts").asInt()).isZero();
    call(409, "POST", path, admin, null, null);
    checkout.recover();
    checkout.recover();
    assertThat(checkout.get(actor, orderId).state()).isEqualTo(Order.State.REFUNDED);
    assertThat(stock(product)).isOne();
    assertThat(entries(id)).isEqualTo(2);
  }

  @Test
  void newerChargeProgressesPastHundredFailures() throws Exception {
    String product = product(101);
    var pending = new OrderService(store, (order, attempt) -> Gateway.Outcome.UNKNOWN);
    for (int i = 0; i < 100; i++) pending.place(actor, automatic(product));
    jdbc.update(
        "update orders set next_recovery_at=now()-interval '1 day' where product_id=?",
        UUID.fromString(product));
    var fresh = pending.place(actor, automatic(product)).order();
    due(fresh.id());
    var worker =
        new OrderService(
            store,
            (order, attempt) -> {
              if (!order.id().equals(fresh.id())) throw new IllegalStateException("offline");
              return gateway.execute(order, attempt);
            });
    worker.recover();
    assertThat(checkout.get(actor, fresh.id()).state()).isEqualTo(Order.State.PAID);
    worker.recover();
    assertThat(
            jdbc.queryForObject(
                "select count(*) from orders where product_id=? and state='PAYING' and recovery_attempts=1",
                Integer.class,
                UUID.fromString(product)))
        .isEqualTo(100);
    assertThat(stock(product)).isZero();
    jdbc.update(
        "update orders set next_recovery_at=now() where product_id=? and state='PAYING'",
        UUID.fromString(product));
    checkout.recover();
    checkout.recover();
  }

  @Test
  void concurrentWorkersClaimOneIntent() throws Exception {
    String product = product(1);
    var pending = new OrderService(store, (order, attempt) -> Gateway.Outcome.UNKNOWN);
    var target = pending.place(actor, automatic(product)).order();
    due(target.id());
    var calls = new AtomicInteger();
    Gateway counting =
        (order, attempt) -> {
          if (target.id().equals(order.id())) calls.incrementAndGet();
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          return gateway.execute(order, attempt);
        };
    race(
        8,
        () -> {
          new OrderService(store, counting).recover();
          return null;
        });
    assertThat(calls.get()).isOne();
    assertThat(entries(target.id().toString())).isOne();
  }

  @Test
  void refundDenialContractHoldsForRepeatedCalls() throws Exception {
    String product = product(1);
    String key = key();
    String id = place(201, product, key, true, "SUCCESS").get("id").asText();
    jdbc.update(
        "insert into payments(id,order_id,operation,amount,outcome) values(?,?,'REFUND',2000,'DECLINED')",
        UUID.randomUUID(),
        UUID.fromString(id));
    for (int i = 0; i < 2; i++) {
      var problem = call(422, "POST", "/orders/" + id + "/refunds", buyer, null, null);
      assertThat(problem.get("code").asText()).isEqualTo("REFUND_DECLINED");
      assertThat(problem.path("title").asText()).isEqualTo("Unprocessable Entity");
      assertThat(problem.path("detail").asText()).isEqualTo("Unprocessable Entity");
    }
    assertThat(place(422, product, key, true, "SUCCESS").get("code").asText())
        .isEqualTo("REFUND_DECLINED");
    checkout.recover();
    assertThat(call(200, "GET", "/orders/" + id, buyer, null, null).get("state").asText())
        .isEqualTo("REFUND_DECLINED");
    assertThat(stock(product)).isZero();
    assertThat(entries(id)).isEqualTo(2);
  }

  @Test
  void schemaUpgradePreservesLiveOrdersAndAssignsGracePeriod() {
    String schema = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
    var source = jdbc.getDataSource();
    var initial = Flyway.configure().dataSource(source).schemas(schema).target("1").load();
    initial.migrate();
    UUID user = UUID.randomUUID(), product = UUID.randomUUID();
    jdbc.update(
        "insert into " + schema + ".users(id,email,password_hash,role) values(?,?,?,'USER')",
        user,
        mail(),
        key());
    jdbc.update(
        "insert into " + schema + ".products(id,name,unit_price,stock) values(?,'fixture',50,3)",
        product);
    for (String state : List.of("RESERVED", "PAYING", "REFUNDING", "PAID")) {
      jdbc.update(
          "insert into "
              + schema
              + ".orders(id,user_id,product_id,quantity,amount,request_key,auto_pay,scenario,state,created_at) values(?,?,?,1,50,?,false,'SUCCESS',?,now()-interval '30 days')",
          UUID.randomUUID(),
          user,
          product,
          UUID.randomUUID(),
          state);
    }
    var latest = Flyway.configure().dataSource(source).schemas(schema).load();
    assertThat(latest.migrate().migrationsExecuted).isPositive();
    latest.validate();
    assertThat(latest.migrate().migrationsExecuted).isZero();
    assertThat(
            jdbc.queryForObject(
                "select count(*) from "
                    + schema
                    + ".orders where expires_at>now()+interval '29 minutes' and state='RESERVED'",
                Integer.class))
        .isOne();
    assertThat(
            jdbc.queryForObject(
                "select count(*) from " + schema + ".orders where next_recovery_at<=now()",
                Integer.class))
        .isEqualTo(2);
    assertThat(jdbc.queryForObject("select count(*) from " + schema + ".orders", Integer.class))
        .isEqualTo(4);
    assertThat(jdbc.queryForObject("select stock from " + schema + ".products", Integer.class))
        .isEqualTo(3);
  }

  @Test
  void generatedContractMatchesHttp() throws Exception {
    var spec = call(200, "GET", "/v3/api-docs", null, null, null);
    var responses = spec.path("paths").path("/api/v1/orders").path("post").path("responses");
    for (String status : List.of("201", "200", "202")) {
      assertThat(
              responses
                  .path(status)
                  .path("content")
                  .path("application/json")
                  .path("schema")
                  .path("$ref")
                  .asText())
          .endsWith("Receipt");
    }
    assertThat(
            responses
                .path("409")
                .path("content")
                .path("application/problem+json")
                .path("examples")
                .has("OUT_OF_STOCK"))
        .isTrue();
    assertThat(
            spec.path("components")
                .path("schemas")
                .path("Receipt")
                .path("properties")
                .has("expiresAt"))
        .isTrue();
    assertThat(
            spec.path("paths")
                .path("/api/v1/orders/{id}/recovery-attempts")
                .path("post")
                .path("responses")
                .has("202"))
        .isTrue();
    assertThat(spec.path("paths").path("/api/v1/sessions").path("post").path("security").isEmpty())
        .isTrue();
    var path = Path.of("build", "openapi.json");
    ((ObjectNode) spec).remove("servers");
    json.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), spec);
  }

  @Test
  void publicSurfaceAndDefaultDeny() throws Exception {
    assertThat(call(200, "GET", "/actuator/health", null, null, null).path("status").asText())
        .isEqualTo("UP");
    call(200, "GET", "/swagger-ui/index.html", null, null, null);
    assertThat(
            call(200, "GET", "/v3/api-docs", null, null, null)
                .at("/components/securitySchemes/bearer/scheme")
                .asText())
        .isEqualTo("bearer");
    for (String path : List.of("/orders", "/products", "/actuator/env"))
      call(401, "GET", path, null, null, null);
    call(403, "POST", "/products", buyer, Map.of(), null);
    call(401, "GET", "/products", "malformed", null, null);
    call(404, "GET", "/missing", buyer, null, null);
  }

  @Test
  void registrationValidationAndLimit() throws Exception {
    String email = mail();
    call(
        400,
        "POST",
        "/users",
        null,
        Map.of("email", email, "password", password, "role", "ADMIN"),
        null);
    call(400, "POST", "/users", null, Map.of("email", email, "password", "short"), null);
    call(201, "POST", "/users", null, credentials(email), null);
    call(409, "POST", "/users", null, credentials(email.toUpperCase(Locale.ROOT)), null);
    assertThat(accounts.find(email).orElseThrow().hash()).startsWith("$argon2id$");
    for (int i = 0; i < 5; i++)
      call(401, "POST", "/sessions", null, Map.of("email", email, "password", key()), null);
    call(429, "POST", "/sessions", null, credentials(email), null);
  }

  @Test
  void refreshReuseRevokesRotatedSession() throws Exception {
    var user = newUser();
    var body = Map.of("refreshToken", user.get("refreshToken").asText());
    call(401, "GET", "/products", body.get("refreshToken"), null, null);
    call(
        401,
        "POST",
        "/sessions/refresh",
        null,
        Map.of("refreshToken", user.get("accessToken").asText()),
        null);
    var next = call(200, "POST", "/sessions/refresh", null, body, null);
    call(200, "GET", "/products", next.path("accessToken").asText(), null, null);
    call(401, "POST", "/sessions/refresh", null, body, null);
    call(401, "GET", "/products", next.path("accessToken").asText(), null, null);
    call(
        401,
        "POST",
        "/sessions/refresh",
        null,
        Map.of("refreshToken", next.get("refreshToken").asText()),
        null);
  }

  @Test
  void logout() throws Exception {
    var pair = newUser();
    String access = pair.get("accessToken").asText();
    call(204, "DELETE", "/sessions/current", access, null, null);
    call(401, "GET", "/orders", access, null, null);
    call(
        401,
        "POST",
        "/sessions/refresh",
        null,
        Map.of("refreshToken", pair.get("refreshToken").asText()),
        null);
  }

  @Test
  void othersCannotReadOrMutate() throws Exception {
    String product = product(1);
    String path = "/orders/" + place(201, product, key(), false, "SUCCESS").get("id").asText();
    String stranger = newUser().get("accessToken").asText();
    call(404, "GET", path, stranger, null, null);
    for (String action : List.of("payments", "refunds", "cancellations"))
      call(404, "POST", path + "/" + action, stranger, null, null);
    assertThat(call(200, "GET", "/orders", stranger, null, null).size()).isZero();
    call(200, "GET", path, admin, null, null);
    call(200, "GET", path, buyer, null, null);
    call(200, "POST", path + "/cancellations", buyer, null, null);
    call(200, "POST", path + "/cancellations", buyer, null, null);
    call(409, "POST", path + "/payments", buyer, null, null);
    assertThat(stock(product)).isOne();
  }

  @Test
  void validationAndShortage() throws Exception {
    String product = product(0);
    var body = Map.of("productId", product, "quantity", 1);
    call(400, "POST", "/orders", buyer, body, null);
    call(400, "POST", "/orders", buyer, body, "invalid");
    for (Number n : List.of(0, -1, 1001, 1.5))
      call(400, "POST", "/orders", buyer, Map.of("productId", product, "quantity", n), key());
    call(400, "GET", "/orders?page=-1", buyer, null, null);
    call(404, "GET", "/products/" + key(), buyer, null, null);
    assertThat(place(409, product, key(), true, "SUCCESS").path("code").asText())
        .isEqualTo("OUT_OF_STOCK");
  }

  @Test
  void declineReleasesExactlyOnce() throws Exception {
    String product = product(1);
    String key = key();
    String order = place(422, product, key, true, "DECLINE").path("orderId").asText();
    place(422, product, key, true, "DECLINE");
    assertThat(stock(product)).isOne();
    assertThat(entries(order)).isOne();
  }

  @ParameterizedTest
  @ValueSource(strings = {"SUCCESS", "RETRY_ONCE", "TIMEOUT_AFTER_COMMIT", "SLOW"})
  void chargeThenRefund(String scenario) throws Exception {
    String product = product(2);
    String key = key();
    var receipt = place(201, product, key, true, scenario);
    String id = receipt.get("id").asText();
    assertThat(receipt.path("state").asText()).isEqualTo("PAID");
    assertThat(place(200, product, key, true, scenario)).isEqualTo(receipt);
    place(409, product, key, false, scenario);
    assertThat(stock(product)).isOne();
    call(409, "POST", "/orders/" + id + "/cancellations", buyer, null, null);
    for (int i = 0; i < 2; i++) call(200, "POST", "/orders/" + id + "/refunds", buyer, null, null);
    assertThat(stock(product)).isEqualTo(2);
    assertThat(entries(id)).isEqualTo(2);
  }

  @Test
  void concurrentReplayAndRefund() throws Exception {
    String product = product(1);
    String key = key();
    var results = race(18, () -> place(0, product, key, true, "SUCCESS"));
    String id = results.get(0).path("id").asText();
    assertThat(results)
        .allMatch(r -> r.path("id").asText().equals(id) && r.path("state").asText().equals("PAID"));
    assertThat(entries(id)).isOne();
    assertThat(stock(product)).isZero();
    race(12, () -> call(200, "POST", "/orders/" + id + "/refunds", buyer, null, null));
    assertThat(stock(product)).isOne();
    assertThat(entries(id)).isEqualTo(2);
  }

  @Test
  void competingReservations() throws Exception {
    String product = product(5);
    var results = race(24, () -> place(0, product, key(), true, "SUCCESS"));
    assertThat(results.stream().filter(r -> "PAID".equals(r.path("state").asText()))).hasSize(5);
    assertThat(results.stream().filter(r -> "OUT_OF_STOCK".equals(r.path("code").asText())))
        .hasSize(19);
    assertThat(stock(product)).isZero();
  }

  @Test
  void payAndCancelRace() throws Exception {
    String product = product(1);
    String id = place(201, product, key(), false, "SUCCESS").get("id").asText();
    String path = "/orders/" + id;
    var sequence = new AtomicInteger();
    race(
        14,
        () ->
            call(
                0,
                "POST",
                path + (sequence.incrementAndGet() % 2 == 0 ? "/payments" : "/cancellations"),
                buyer,
                null,
                null));
    String state = call(200, "GET", path, buyer, null, null).get("state").asText();
    assertThat(state).isIn("CANCELLED", "PAID");
    boolean paid = "PAID".equals(state);
    assertThat(entries(id)).isEqualTo(paid ? 1 : 0);
    assertThat(stock(product)).isEqualTo(paid ? 0 : 1);
  }

  @Test
  void timeoutAcrossBothAttemptsReconcilesWithoutAnotherCharge() throws Exception {
    String product = product(1);
    var uncertain =
        new OrderService(
            store,
            (order, attempt) -> {
              gateway.execute(order, attempt);
              return Gateway.Outcome.UNKNOWN;
            });
    var request =
        new Order.Request(
            UUID.fromString(product), 1, UUID.randomUUID(), true, Order.Scenario.SUCCESS);
    var pending = uncertain.place(actor, request).order();
    assertThat(pending.pending()).isTrue();
    assertThat(entries(pending.id().toString())).isOne();
    jdbc.update(
        "update orders set next_recovery_at=now()-interval '1 minute' where id=?", pending.id());
    checkout.recover();
    assertThat(checkout.get(actor, pending.id()).state()).isEqualTo(Order.State.PAID);
    assertThat(entries(pending.id().toString())).isOne();
    assertThat(stock(product)).isZero();
  }

  @Test
  void reservationAndOrderRollBackTogether() throws Exception {
    String product = product(1);
    var request =
        new Order.Request(
            UUID.fromString(product), 1, UUID.randomUUID(), false, Order.Scenario.SUCCESS);
    assertThatThrownBy(
            () ->
                store.atomic(
                    () -> {
                      store.reserve(actor, request);
                      throw new IllegalStateException("rollback");
                    }))
        .hasRootCauseInstanceOf(IllegalStateException.class)
        .hasRootCauseMessage("rollback");
    assertThat(stock(product)).isOne();
    assertThat(
            jdbc.queryForObject(
                "select count(*) from orders where product_id=?",
                Integer.class,
                request.productId()))
        .isZero();
  }

  @Test
  void manualApprovalThenReplay() throws Exception {
    String product = product(1);
    String id = place(201, product, key(), false, "SUCCESS").get("id").asText();
    for (int i = 0; i < 2; i++) {
      JsonNode paid = call(200, "POST", "/orders/" + id + "/payments", buyer, null, null);
      assertThat(paid.path("state").asText()).isEqualTo("PAID");
    }
    assertThat(entries(id)).isOne();
    assertThat(stock(product)).isZero();
  }

  @Test
  void simultaneousRefreshHasOneWinnerAndRevokesFamily() throws Exception {
    var body = Map.of("refreshToken", newUser().get("refreshToken").asText());
    var results = race(2, () -> call(0, "POST", "/sessions/refresh", null, body, null));
    assertThat(results.stream().filter(r -> r.has("accessToken"))).hasSize(1);
    assertThat(results.stream().filter(r -> r.path("status").asInt() == 401)).hasSize(1);
    String token =
        results.stream()
            .filter(r -> r.has("accessToken"))
            .findFirst()
            .orElseThrow()
            .get("accessToken")
            .asText();
    call(401, "GET", "/products", token, null, null);
  }

  @Test
  void loginMustWorkEvenWhenClientSendsExpiredHeader() throws Exception {
    String email = mail();
    call(201, "POST", "/users", null, credentials(email), null);
    call(200, "POST", "/sessions", "expired", credentials(email), null);
  }

  @Test
  void refundIsReconciledAfterResponseLoss() throws Exception {
    String product = product(1);
    var request =
        new Order.Request(
            UUID.fromString(product), 1, UUID.randomUUID(), true, Order.Scenario.SUCCESS);
    var original = checkout.place(actor, request).order();
    var uncertain =
        new OrderService(
            store,
            (order, attempt) -> {
              gateway.execute(order, attempt);
              return Gateway.Outcome.UNKNOWN;
            });
    var refund = uncertain.act(actor, original.id(), Order.Action.REFUND);
    assertThat(refund.state()).isEqualTo(Order.State.REFUNDING);
    assertThat(stock(product)).isZero();
    assertThat(entries(original.id().toString())).isEqualTo(2);
    jdbc.update(
        "update orders set next_recovery_at=now()-interval '1 minute' where id=?", original.id());
    checkout.recover();
    checkout.recover();
    assertThat(checkout.get(actor, original.id()).state()).isEqualTo(Order.State.REFUNDED);
    assertThat(stock(product)).isOne();
    assertThat(entries(original.id().toString())).isEqualTo(2);
  }
}
