package dev.sandbox.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sandbox.order.application.OrderService;
import dev.sandbox.order.application.port.in.Checkout;
import dev.sandbox.order.application.port.out.Accounts;
import dev.sandbox.order.application.port.out.Gateway;
import dev.sandbox.order.application.port.out.Store;
import dev.sandbox.order.domain.Identity;
import dev.sandbox.order.domain.Order;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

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
    call(409, "POST", "/users", null, credentials(email.toUpperCase(java.util.Locale.ROOT)), null);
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
    var sequence = new java.util.concurrent.atomic.AtomicInteger();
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
    jdbc.update("update orders set updated_at=now()-interval '1 minute' where id=?", pending.id());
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
    jdbc.update("update orders set updated_at=now()-interval '1 minute' where id=?", original.id());
    checkout.recover();
    checkout.recover();
    assertThat(checkout.get(actor, original.id()).state()).isEqualTo(Order.State.REFUNDED);
    assertThat(stock(product)).isOne();
    assertThat(entries(original.id().toString())).isEqualTo(2);
  }
}
