package dev.sandbox.order.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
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
    Instant createdAt,
    Instant expiresAt,
    int recoveryAttempts,
    Instant nextRecoveryAt,
    UUID recoveryToken) {
  private static final int MAX_RECOVERIES = 5;

  public enum State {
    RESERVED,
    PAYING,
    PAID,
    DECLINED,
    CANCELLED,
    REFUNDING,
    REFUNDED,
    REFUND_DECLINED,
    PAYMENT_REVIEW,
    REFUND_REVIEW,
    EXPIRED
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

  public static Order place(
      Identity buyer, Product product, Request request, Instant now, Duration ttl) {
    if (ttl.isNegative() || ttl.isZero())
      throw new IllegalArgumentException("Invalid reservation TTL");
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
        now,
        request.autoPay() ? null : now.plus(ttl),
        0,
        request.autoPay() ? now.plusSeconds(30) : null,
        null);
  }

  public Order replay(Request request) {
    if (!request.equals(new Request(productId, quantity, requestKey, autoPay, scenario)))
      throw new Failure(Failure.Code.IDEMPOTENCY_CONFLICT);
    return this;
  }

  public boolean pending() {
    return state == State.PAYING || state == State.REFUNDING;
  }

  public boolean reviewRequired() {
    return state == State.PAYMENT_REVIEW || state == State.REFUND_REVIEW;
  }

  public boolean releasesStock() {
    return switch (state) {
      case EXPIRED, CANCELLED, DECLINED, REFUNDED -> true;
      default -> false;
    };
  }

  public Order expire(Instant now) {
    if (state == State.RESERVED && !now.isBefore(expiresAt)) return terminal(State.EXPIRED);
    return this;
  }

  public Order act(Action action, Instant now) {
    // 스케줄러보다 결제 요청이 먼저 도착해도 기한이 지난 예약은 승인하지 않는다.
    var current = expire(now);
    if (action != Action.REFUND && current.state == State.EXPIRED) return current;
    return switch (action) {
      case PAY ->
          switch (state) {
            case RESERVED -> begin(State.PAYING, now);
            case PAYING, PAID, DECLINED, PAYMENT_REVIEW -> this;
            default -> throw new Failure(Failure.Code.INVALID_TRANSITION);
          };
      case CANCEL ->
          switch (state) {
            case RESERVED -> terminal(State.CANCELLED);
            case CANCELLED -> this;
            default -> throw new Failure(Failure.Code.INVALID_TRANSITION);
          };
      case REFUND ->
          switch (state) {
            case PAID -> begin(State.REFUNDING, now);
            case REFUNDING, REFUNDED, REFUND_DECLINED, REFUND_REVIEW -> this;
            default -> throw new Failure(Failure.Code.INVALID_TRANSITION);
          };
    };
  }

  public Order settle(Order intent, boolean approved) {
    if (!sameAttempt(intent)) return this;
    if (state == State.REFUNDING)
      return terminal(approved ? State.REFUNDED : State.REFUND_DECLINED);
    return terminal(approved ? State.PAID : State.DECLINED);
  }

  public Order claim(Instant now) {
    if (!pending() || nextRecoveryAt.isAfter(now)) return this;
    // 마지막 시도 중 작업자가 종료됐다면 권한 만료 뒤 추가 호출 없이 수동 확인으로 넘긴다.
    if (recoveryAttempts >= MAX_RECOVERIES) return review();
    return change(state, recoveryAttempts + 1, now.plusSeconds(60), UUID.randomUUID());
  }

  public Order defer(Order intent, Instant now) {
    if (!sameAttempt(intent) || recoveryToken == null) return this;
    if (recoveryAttempts >= MAX_RECOVERIES) return review();
    return change(state, recoveryAttempts, now.plusSeconds(15L << (recoveryAttempts - 1)), null);
  }

  public Order requeue(Instant now) {
    return switch (state) {
      case PAYMENT_REVIEW -> change(State.PAYING, 0, now, null);
      case REFUND_REVIEW -> change(State.REFUNDING, 0, now, null);
      default -> throw new Failure(Failure.Code.INVALID_TRANSITION);
    };
  }

  private boolean sameAttempt(Order intent) {
    // 같은 상태로 재등록될 수 있어 늦게 도착한 응답은 시도 시각과 토큰까지 대조한다.
    return pending()
        && id.equals(intent.id)
        && state == intent.state
        && recoveryAttempts == intent.recoveryAttempts
        && nextRecoveryAt.equals(intent.nextRecoveryAt)
        && Objects.equals(recoveryToken, intent.recoveryToken);
  }

  private Order review() {
    return terminal(state == State.PAYING ? State.PAYMENT_REVIEW : State.REFUND_REVIEW);
  }

  private Order terminal(State next) {
    return change(next, recoveryAttempts, null, null);
  }

  private Order begin(State next, Instant now) {
    // 결제가 시작되면 예약 기한을 지워 승인 여부가 불명인 동안 재고를 보호한다.
    return change(next, 0, now.plusSeconds(30), null);
  }

  private Order change(State next, int attempts, Instant due, UUID token) {
    return new Order(
        id,
        userId,
        productId,
        quantity,
        amount,
        requestKey,
        autoPay,
        scenario,
        next,
        createdAt,
        null,
        attempts,
        due,
        token);
  }
}
