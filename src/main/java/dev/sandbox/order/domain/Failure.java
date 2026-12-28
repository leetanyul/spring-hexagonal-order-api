package dev.sandbox.order.domain;

public final class Failure extends RuntimeException {
  public enum Code {
    INVALID_INPUT,
    INVALID_CREDENTIALS,
    ACCOUNT_EXISTS,
    LOGIN_LIMIT,
    FORBIDDEN,
    NOT_FOUND,
    OUT_OF_STOCK,
    IDEMPOTENCY_CONFLICT,
    INVALID_TRANSITION,
    PAYMENT_DECLINED,
    REFUND_DECLINED,
    RESERVATION_EXPIRED,
    UNAVAILABLE
  }

  private final Code code;

  public Failure(Code code) {
    super(code.name());
    this.code = code;
  }

  public Code code() {
    return code;
  }
}
