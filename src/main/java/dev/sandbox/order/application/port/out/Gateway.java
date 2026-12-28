package dev.sandbox.order.application.port.out;

import dev.sandbox.order.domain.Order;

public interface Gateway {
  enum Outcome {
    SUCCESS,
    DECLINED,
    UNKNOWN
  }

  Outcome execute(Order order, int attempt);
}
