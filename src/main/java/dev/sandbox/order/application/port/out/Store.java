package dev.sandbox.order.application.port.out;

import dev.sandbox.order.domain.Identity;
import dev.sandbox.order.domain.Order;
import dev.sandbox.order.domain.Product;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public interface Store {
  <T> T atomic(Supplier<T> work);

  void add(Product product);

  Product product(UUID id);

  List<Product> products(int page);

  List<Order> mine(UUID owner, int page);

  Optional<Order> lockRequest(UUID owner, UUID key);

  Order reserve(Identity buyer, Order.Request request);

  Order order(UUID id, boolean lock);

  void save(Order order, boolean releaseStock);

  Instant now();

  List<UUID> due();

  Optional<Order> lockDue(UUID id);

  List<UUID> overdue();

  List<Order> reviews(int page);

  long backlog();
}
