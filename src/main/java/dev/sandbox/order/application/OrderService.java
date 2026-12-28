package dev.sandbox.order.application;

import dev.sandbox.order.application.port.in.Checkout;
import dev.sandbox.order.application.port.out.Gateway;
import dev.sandbox.order.application.port.out.Store;
import dev.sandbox.order.domain.Identity;
import dev.sandbox.order.domain.Order;
import dev.sandbox.order.domain.Product;
import java.util.List;
import java.util.UUID;

public final class OrderService implements Checkout {
  private final Store store;
  private final Gateway gateway;

  public OrderService(Store store, Gateway gateway) {
    this.store = store;
    this.gateway = gateway;
  }

  public Product add(Identity actor, String name, long unitPrice, int stock) {
    actor.requireAdmin();
    Product product = new Product(UUID.randomUUID(), name, unitPrice, stock);
    return store.atomic(
        () -> {
          store.add(product);
          return product;
        });
  }

  public Product product(UUID id) {
    return store.product(id);
  }

  public List<Product> products(int page) {
    return store.products(page);
  }

  public List<Order> mine(Identity actor, int page) {
    return store.mine(actor.id(), page);
  }

  public Placement place(Identity actor, Order.Request request) {
    Placement placement =
        store.atomic(
            () ->
                store
                    .lockRequest(actor.id(), request.requestKey())
                    .map(order -> new Placement(order.replay(request), false))
                    .orElseGet(() -> new Placement(store.reserve(actor, request), true)));
    return new Placement(finish(placement.order()), placement.created());
  }

  public Order get(Identity actor, UUID id) {
    return accessible(actor, id, false);
  }

  private Order accessible(Identity actor, UUID id, boolean lock) {
    Order order = store.order(id, lock);
    actor.requireOwner(order.userId());
    return order;
  }

  public Order act(Identity actor, UUID id, Order.Action action) {
    Order requested =
        store.atomic(
            () -> {
              Order existing = accessible(actor, id, true);
              Order changed = existing.act(action);
              if (changed != existing) store.save(changed, action == Order.Action.CANCEL);
              return changed;
            });
    return finish(requested);
  }

  public void recover() {
    store.pending().forEach(this::finish);
  }

  private Order finish(Order requested) {
    if (!requested.pending()) return requested;
    // 게이트웨이 호출 동안 주문 또는 재고 잠금을 보유하지 않는다.
    for (int attempt = 1; attempt <= 2; attempt++) {
      Gateway.Outcome result = gateway.execute(requested, attempt);
      if (result != Gateway.Outcome.UNKNOWN) {
        return store.atomic(
            () -> {
              Order current = store.order(requested.id(), true);
              Order changed = current.settle(requested.state(), result == Gateway.Outcome.SUCCESS);
              if (changed != current) store.save(changed, changed.state() != Order.State.PAID);
              return changed;
            });
      }
    }
    return requested;
  }
}
