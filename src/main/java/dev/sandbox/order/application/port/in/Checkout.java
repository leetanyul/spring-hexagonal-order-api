package dev.sandbox.order.application.port.in;

import dev.sandbox.order.domain.Identity;
import dev.sandbox.order.domain.Order;
import dev.sandbox.order.domain.Product;
import java.util.List;
import java.util.UUID;

public interface Checkout {
  record Placement(Order order, boolean created) {}

  Product add(Identity actor, String name, long unitPrice, int stock);

  Product product(UUID id);

  List<Product> products(int page);

  Placement place(Identity actor, Order.Request request);

  Order get(Identity actor, UUID id);

  List<Order> mine(Identity actor, int page);

  Order act(Identity actor, UUID id, Order.Action action);

  List<Order> reviews(Identity actor, int page);

  Order requeue(Identity actor, UUID id);

  void recover();
}
