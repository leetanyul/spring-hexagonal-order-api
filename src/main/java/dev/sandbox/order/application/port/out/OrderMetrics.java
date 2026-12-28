package dev.sandbox.order.application.port.out;

public interface OrderMetrics {
  enum Stock {
    RESERVED,
    SOLD_OUT,
    CONFLICT
  }

  enum Stage {
    EXPIRY,
    CLAIM,
    RECOVERY,
    RESCHEDULE,
    MANUAL
  }

  OrderMetrics NONE = new OrderMetrics() {};

  default void stock(Stock event) {}

  default void failure(Stage stage) {}

  default void backlog(long waiting) {}
}
