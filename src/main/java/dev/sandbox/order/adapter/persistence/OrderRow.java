package dev.sandbox.order.adapter.persistence;

import dev.sandbox.order.domain.Order;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "orders")
class OrderRow {
  @Id UUID id;
  UUID userId;
  UUID productId;
  int quantity;
  long amount;
  UUID requestKey;
  boolean autoPay;

  @Enumerated(EnumType.STRING)
  Order.Scenario scenario;

  @Enumerated(EnumType.STRING)
  Order.State state;

  Instant createdAt;
  Instant updatedAt;

  protected OrderRow() {}

  OrderRow(Order order) {
    id = order.id();
    userId = order.userId();
    productId = order.productId();
    quantity = order.quantity();
    amount = order.amount();
    requestKey = order.requestKey();
    autoPay = order.autoPay();
    scenario = order.scenario();
    state = order.state();
    createdAt = order.createdAt();
    updatedAt = createdAt;
  }

  Order domain() {
    return new Order(
        id, userId, productId, quantity, amount, requestKey, autoPay, scenario, state, createdAt);
  }
}
