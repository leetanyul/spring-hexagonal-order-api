package dev.sandbox.order.adapter.web;

import dev.sandbox.order.application.port.in.Authentication.Principal;
import dev.sandbox.order.application.port.in.Checkout;
import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Order;
import dev.sandbox.order.domain.Product;
import io.opentelemetry.api.trace.Span;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class OrdersController {
  private final Checkout checkout;
  private final boolean mockFailures;

  OrdersController(Checkout checkout, @Value("${orders.mock-failures}") boolean mockFailures) {
    this.checkout = checkout;
    this.mockFailures = mockFailures;
  }

  record NewProduct(
      @NotBlank @Size(max = 100) String name,
      @Min(1) @Max(1000000000) long unitPrice,
      @NotNull @Min(0) @Max(1000000000) Integer stock) {}

  record NewOrder(
      @NotNull UUID productId,
      @Min(1) @Max(1000) int quantity,
      @Schema(defaultValue = "true") Boolean autoPay,
      @Schema(defaultValue = "SUCCESS") Order.Scenario scenario) {}

  record Receipt(
      UUID id,
      UUID productId,
      int quantity,
      long amount,
      Order.State state,
      Instant createdAt,
      @Schema(
              types = {"string", "null"},
              format = "date-time")
          Instant expiresAt,
      int recoveryAttempts,
      @Schema(
              types = {"string", "null"},
              format = "date-time")
          Instant nextRecoveryAt) {
    static Receipt from(Order order) {
      return new Receipt(
          order.id(),
          order.productId(),
          order.quantity(),
          order.amount(),
          order.state(),
          order.createdAt(),
          order.expiresAt(),
          order.recoveryAttempts(),
          order.nextRecoveryAt());
    }
  }

  @PostMapping("/products")
  @ResponseStatus(HttpStatus.CREATED)
  Product add(@AuthenticationPrincipal Principal actor, @Valid @RequestBody NewProduct request) {
    return checkout.add(
        actor.identity(), request.name().strip(), request.unitPrice(), request.stock());
  }

  @GetMapping("/products")
  List<Product> products(@RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page) {
    return checkout.products(page);
  }

  @GetMapping("/products/{id}")
  Product product(@PathVariable UUID id) {
    return checkout.product(id);
  }

  @Operation(
      summary = "주문 생성 또는 멱등 재조회",
      description = "같은 주문은 같은 UUID와 본문을 유지합니다. 자동 결제 기본값은 true입니다.")
  @PostMapping("/orders")
  ResponseEntity<?> place(
      @AuthenticationPrincipal Principal actor,
      @Parameter(example = "7cc41659-428f-4fa6-91c5-b63bc4012dfb") @RequestHeader("Idempotency-Key")
          UUID key,
      @Valid @RequestBody NewOrder request) {
    Order.Scenario scenario =
        request.scenario() == null ? Order.Scenario.SUCCESS : request.scenario();
    if (!mockFailures && scenario != Order.Scenario.SUCCESS)
      throw new Failure(Failure.Code.INVALID_INPUT);
    var result =
        checkout.place(
            actor.identity(),
            new Order.Request(
                request.productId(),
                request.quantity(),
                key,
                !Boolean.FALSE.equals(request.autoPay()),
                scenario));
    return response(result.order(), result.created());
  }

  @GetMapping("/orders/{id}")
  Receipt get(@AuthenticationPrincipal Principal actor, @PathVariable UUID id) {
    return Receipt.from(checkout.get(actor.identity(), id));
  }

  @GetMapping("/orders")
  List<Receipt> mine(
      @AuthenticationPrincipal Principal actor,
      @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page) {
    return checkout.mine(actor.identity(), page).stream().map(Receipt::from).toList();
  }

  @PostMapping("/orders/{id}/payments")
  ResponseEntity<?> pay(@AuthenticationPrincipal Principal actor, @PathVariable UUID id) {
    return response(checkout.act(actor.identity(), id, Order.Action.PAY), false);
  }

  @PostMapping("/orders/{id}/cancellations")
  ResponseEntity<?> cancel(@AuthenticationPrincipal Principal actor, @PathVariable UUID id) {
    return response(checkout.act(actor.identity(), id, Order.Action.CANCEL), false);
  }

  @PostMapping("/orders/{id}/refunds")
  ResponseEntity<?> refund(@AuthenticationPrincipal Principal actor, @PathVariable UUID id) {
    return response(checkout.act(actor.identity(), id, Order.Action.REFUND), false);
  }

  @Operation(summary = "관리자 전용 수동 확인 목록")
  @GetMapping("/recovery-reviews")
  List<Receipt> reviews(
      @AuthenticationPrincipal Principal actor,
      @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page) {
    return checkout.reviews(actor.identity(), page).stream().map(Receipt::from).toList();
  }

  @Operation(summary = "관리자 확인 후 복구 대기열에 다시 등록")
  @PostMapping("/orders/{id}/recovery-attempts")
  ResponseEntity<?> requeue(@AuthenticationPrincipal Principal actor, @PathVariable UUID id) {
    return response(checkout.requeue(actor.identity(), id), false);
  }

  private ResponseEntity<?> response(Order order, boolean created) {
    Span.current().setAttribute("order.state", order.state().name());
    Failure.Code code =
        switch (order.state()) {
          case DECLINED -> Failure.Code.PAYMENT_DECLINED;
          case REFUND_DECLINED -> Failure.Code.REFUND_DECLINED;
          case EXPIRED -> Failure.Code.RESERVATION_EXPIRED;
          default -> null;
        };
    if (code != null) {
      var failureStatus =
          order.state() == Order.State.EXPIRED
              ? HttpStatus.CONFLICT
              : HttpStatus.UNPROCESSABLE_CONTENT;
      var problem = Problems.problem(failureStatus, code.name());
      problem.setProperty("orderId", order.id());
      return ResponseEntity.status(failureStatus)
          .contentType(MediaType.APPLICATION_PROBLEM_JSON)
          .body(problem);
    }
    HttpStatus status =
        order.pending() || order.reviewRequired()
            ? HttpStatus.ACCEPTED
            : created ? HttpStatus.CREATED : HttpStatus.OK;
    return ResponseEntity.status(status).body(Receipt.from(order));
  }
}
