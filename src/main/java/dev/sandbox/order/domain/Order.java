package dev.sandbox.order.domain;

import java.time.Instant;
import java.util.UUID;

public record Order(
    UUID id,
    UUID userId,
    UUID productId,
    int quantity,
    long amount,
    UUID requestKey,
    boolean autoPay,
    Scenario scenario,
    State state,
    Instant createdAt) {
  public enum State {
    RESERVED,
    PAYING,
    PAID,
    DECLINED,
    CANCELLED,
    REFUNDING,
    REFUNDED
  }

  public enum Scenario {
    SUCCESS,
    DECLINE,
    SLOW,
    RETRY_ONCE,
    TIMEOUT_AFTER_COMMIT
  }

  public enum Action {
    PAY,
    CANCEL,
    REFUND
  }

  public record Request(
      UUID productId, int quantity, UUID requestKey, boolean autoPay, Scenario scenario) {}

  public static Order place(Identity buyer, Product product, Request request, Instant now) {
    return new Order(
        UUID.randomUUID(),
        buyer.id(),
        product.id(),
        request.quantity(),
        product.quote(request.quantity()),
        request.requestKey(),
        request.autoPay(),
        request.scenario(),
        request.autoPay() ? State.PAYING : State.RESERVED,
        now);
  }

  public Order replay(Request request) {
    if (!request.equals(new Request(productId, quantity, requestKey, autoPay, scenario)))
      throw new Failure(Failure.Code.IDEMPOTENCY_CONFLICT);
    return this;
  }

  public boolean pending() {
    return state == State.PAYING || state == State.REFUNDING;
  }

  public Order act(Action action) {
    return switch (action) {
      case PAY ->
          switch (state) {
            case RESERVED -> withState(State.PAYING);
            case PAYING, PAID, DECLINED -> this;
            default -> throw new Failure(Failure.Code.INVALID_TRANSITION);
          };
      case CANCEL ->
          switch (state) {
            case RESERVED -> withState(State.CANCELLED);
            case CANCELLED -> this;
            default -> throw new Failure(Failure.Code.INVALID_TRANSITION);
          };
      case REFUND ->
          switch (state) {
            case PAID -> withState(State.REFUNDING);
            case REFUNDING, REFUNDED -> this;
            default -> throw new Failure(Failure.Code.INVALID_TRANSITION);
          };
    };
  }

  public Order settle(State expected, boolean approved) {
    // 뒤늦은 승인 응답이 이미 시작된 환불을 덮어쓰면 안 된다.
    if (state != expected || !pending()) return this;
    if (state == State.REFUNDING) return approved ? withState(State.REFUNDED) : this;
    return withState(approved ? State.PAID : State.DECLINED);
  }

  private Order withState(State next) {
    return new Order(
        id, userId, productId, quantity, amount, requestKey, autoPay, scenario, next, createdAt);
  }
}
