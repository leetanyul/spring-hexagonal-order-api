package dev.sandbox.order.adapter.web;

import dev.sandbox.order.application.port.in.Authentication.Principal;
import dev.sandbox.order.application.port.in.Checkout;
import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Order;
import dev.sandbox.order.domain.Product;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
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
      UUID id, UUID productId, int quantity, long amount, Order.State state, Instant createdAt) {
    static Receipt from(Order order) {
      return new Receipt(
          order.id(),
          order.productId(),
          order.quantity(),
          order.amount(),
          order.state(),
          order.createdAt());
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
      summary = "재고 예약 후 자동 결제. 동일 요청 재전송 시 동일 UUID 사용",
      responses = {
        @ApiResponse(
            responseCode = "201",
            description = "주문 생성",
            content = @Content(schema = @Schema(implementation = Receipt.class))),
        @ApiResponse(
            responseCode = "200",
            description = "동일 주문 조회",
            content = @Content(schema = @Schema(implementation = Receipt.class))),
        @ApiResponse(responseCode = "202", description = "결제 확인 중"),
        @ApiResponse(responseCode = "409", description = "품절 또는 키 충돌"),
        @ApiResponse(responseCode = "422", description = "결제 거절 및 재고 복원")
      })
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

  private ResponseEntity<?> response(Order order, boolean created) {
    if (order.state() == Order.State.DECLINED) {
      var problem =
          Problems.problem(HttpStatus.UNPROCESSABLE_ENTITY, Failure.Code.PAYMENT_DECLINED.name());
      problem.setProperty("orderId", order.id());
      return ResponseEntity.unprocessableEntity()
          .contentType(MediaType.APPLICATION_PROBLEM_JSON)
          .body(problem);
    }
    HttpStatus status =
        order.pending() ? HttpStatus.ACCEPTED : created ? HttpStatus.CREATED : HttpStatus.OK;
    return ResponseEntity.status(status).body(Receipt.from(order));
  }
}
