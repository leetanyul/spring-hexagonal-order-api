package dev.sandbox.order.adapter.web;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.examples.Example;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
final class OrderContract implements OpenApiCustomizer {
  private static final String ROOT = "/api/v1";
  private static final String ORDERS = ROOT + "/orders";
  private static final String TRACE = "0123456789abcdef0123456789abcdef";
  private static final String ID = "00000000-0000-4000-8000-000000000001";
  private static final Set<String> PUBLIC =
      Set.of(ROOT + "/sessions", ROOT + "/sessions/refresh", ROOT + "/users");

  public void customise(OpenAPI api) {
    api.getComponents()
        .addSchemas(
            "FailureResponse",
            new ObjectSchema()
                .addProperty("type", new StringSchema().format("uri"))
                .addProperty("title", new StringSchema())
                .addProperty("status", new IntegerSchema())
                .addProperty("detail", new StringSchema())
                .addProperty("instance", new StringSchema().format("uri-reference"))
                .addProperty("code", new StringSchema())
                .addProperty("traceId", new StringSchema())
                .addProperty("orderId", new StringSchema().format("uuid"))
                .required(List.of("type", "title", "status", "detail", "code", "traceId")));
    api.getPaths()
        .forEach(
            (path, item) ->
                item.readOperationsMap()
                    .forEach(
                        (method, operation) -> {
                          var responses = operation.getResponses();
                          boolean write = method == PathItem.HttpMethod.POST;
                          if (PUBLIC.contains(path)) operation.setSecurity(List.of());
                          if (write && path.startsWith(ORDERS)) describeOrder(path, responses);
                          if (path.endsWith("/users")) error(responses, 409, "ACCOUNT_EXISTS");
                          if (path.endsWith("/sessions")) error(responses, 429, "LOGIN_LIMIT");
                          if (!path.endsWith("/users"))
                            error(responses, 401, "INVALID_CREDENTIALS");
                          if (!PUBLIC.contains(path)) error(responses, 403, "FORBIDDEN");
                          if (path.contains("{id}") || path.equals(ORDERS) && write)
                            error(responses, 404, "NOT_FOUND");
                          error(responses, 400, "INVALID_INPUT");
                          error(responses, 500, "INTERNAL_ERROR");
                          error(responses, 503, "UNAVAILABLE");
                          responses
                              .values()
                              .forEach(
                                  response ->
                                      response.addHeaderObject(
                                          "X-Trace-Id",
                                          new Header()
                                              .description("문제 응답 traceId 및 로그와 같은 값")
                                              .schema(new StringSchema())));
                        }));
  }

  private void describeOrder(String path, ApiResponses responses) {
    boolean create = path.equals(ORDERS);
    boolean requeue = path.endsWith("/recovery-attempts");
    boolean cancel = path.endsWith("/cancellations");
    boolean refund = path.endsWith("/refunds");
    responses.clear();
    if (create) receipt(responses, 201, "PAID", "신규 주문 또는 예약");
    if (!requeue)
      receipt(
          responses,
          200,
          cancel ? "CANCELLED" : refund ? "REFUNDED" : "PAID",
          "처리 완료 또는 같은 주문 재조회");
    if (!cancel) receipt(responses, 202, refund ? "REFUNDING" : "PAYING", "결과 미확정 또는 관리자 확인 필요");
    error(responses, 409, create ? "OUT_OF_STOCK" : "INVALID_TRANSITION");
    if (create) {
      error(responses, 409, "IDEMPOTENCY_CONFLICT");
      error(responses, 409, "RESERVATION_EXPIRED");
    }
    if (cancel || path.endsWith("/payments")) error(responses, 409, "RESERVATION_EXPIRED");
    if (create || path.endsWith("/payments")) error(responses, 422, "PAYMENT_DECLINED");
    if (create || refund) error(responses, 422, "REFUND_DECLINED");
  }

  private void receipt(ApiResponses responses, int status, String state, String description) {
    var sample = new LinkedHashMap<String, Object>();
    sample.put("id", ID);
    sample.put("productId", "00000000-0000-4000-8000-000000000002");
    sample.put("quantity", 1);
    sample.put("amount", 15000);
    sample.put("state", state);
    sample.put("createdAt", "2026-01-01T00:00:00Z");
    sample.put("expiresAt", null);
    sample.put("recoveryAttempts", 0);
    sample.put("nextRecoveryAt", status == 202 ? "2026-01-01T00:00:30Z" : null);
    responses.addApiResponse(
        String.valueOf(status),
        new ApiResponse()
            .description(description)
            .content(
                new Content()
                    .addMediaType(
                        "application/json",
                        new MediaType()
                            .schema(new Schema<>().$ref("#/components/schemas/Receipt"))
                            .example(sample))));
  }

  private void error(ApiResponses responses, int status, String code) {
    String title = Problems.title(HttpStatus.valueOf(status));
    var response = responses.computeIfAbsent(String.valueOf(status), ignored -> new ApiResponse());
    response.setDescription(title);
    if (response.getContent() == null
        || response.getContent().get("application/problem+json") == null)
      response.setContent(
          new Content()
              .addMediaType(
                  "application/problem+json",
                  new MediaType()
                      .schema(new Schema<>().$ref("#/components/schemas/FailureResponse"))));
    Map<String, Object> example = new LinkedHashMap<>();
    example.put("type", "urn:order:problem:" + code.toLowerCase(Locale.ROOT).replace('_', '-'));
    example.put("title", title);
    example.put("status", status);
    example.put("detail", title);
    example.put("code", code);
    example.put("traceId", TRACE);
    if (status == 422 || code.equals("RESERVATION_EXPIRED")) example.put("orderId", ID);
    response
        .getContent()
        .get("application/problem+json")
        .addExamples(code, new Example().value(example));
  }
}
