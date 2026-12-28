package dev.sandbox.order.application;

import dev.sandbox.order.application.port.in.Checkout;
import dev.sandbox.order.application.port.out.Gateway;
import dev.sandbox.order.application.port.out.OrderMetrics;
import dev.sandbox.order.application.port.out.Store;
import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Identity;
import dev.sandbox.order.domain.Order;
import dev.sandbox.order.domain.Product;
import java.util.List;
import java.util.UUID;

public final class OrderService implements Checkout {
  private final Store store;
  private final Gateway gateway;

  private final OrderMetrics metrics;

  public OrderService(Store store, Gateway gateway) {
    this(store, gateway, OrderMetrics.NONE);
  }

  public OrderService(Store store, Gateway gateway, OrderMetrics metrics) {
    this.metrics = metrics;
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
    Placement placement;
    try {
      placement =
          store.atomic(
              () ->
                  store
                      .lockRequest(actor.id(), request.requestKey())
                      .map(order -> new Placement(replay(order, request), false))
                      .orElseGet(() -> new Placement(store.reserve(actor, request), true)));
    } catch (Failure failure) {
      if (failure.code() == Failure.Code.OUT_OF_STOCK) metrics.stock(OrderMetrics.Stock.SOLD_OUT);
      throw failure;
    }
    if (placement.created()) metrics.stock(OrderMetrics.Stock.RESERVED);
    // 주문과 재고 차감을 먼저 커밋해야 결제 도중 중단돼도 복구 작업이 주문을 찾을 수 있다.
    return new Placement(submit(placement.order()), placement.created());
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
              return persist(existing, existing.act(action, store.now()));
            });
    return submit(requested);
  }

  private Order replay(Order current, Order.Request request) {
    current.replay(request);
    return current.state() == Order.State.RESERVED
        ? persist(current, current.expire(store.now()))
        : current;
  }

  private Order persist(Order current, Order changed) {
    // 도메인이 기존 객체를 돌려주면 이미 처리한 전이다. 재고 복원도 다시 실행하지 않는다.
    if (current != changed) store.save(changed, changed.releasesStock());
    return changed;
  }

  public List<Order> reviews(Identity actor, int page) {
    actor.requireAdmin();
    return store.reviews(page);
  }

  public Order requeue(Identity actor, UUID id) {
    actor.requireAdmin();
    return store.atomic(
        () -> {
          var current = store.order(id, true);
          return persist(current, current.requeue(store.now()));
        });
  }

  public void recover() {
    for (var id : store.overdue()) {
      try {
        store.atomic(
            () -> {
              var current = store.order(id, true);
              return persist(current, current.expire(store.now()));
            });
      } catch (RuntimeException failure) {
        metrics.failure(OrderMetrics.Stage.EXPIRY);
      }
    }
    metrics.backlog(store.backlog());
    // 한 주문의 처리 권한을 얻거나 결과를 저장하는 데 실패해도 다음 주문을 시도한다.
    for (UUID id : store.due()) {
      Order claimed;
      try {
        var intent =
            store.atomic(
                () ->
                    store.lockDue(id).map(current -> persist(current, current.claim(store.now()))));
        if (intent.isEmpty()) continue;
        claimed = intent.get();
      } catch (RuntimeException failure) {
        metrics.failure(OrderMetrics.Stage.CLAIM);
        continue;
      }
      if (claimed.reviewRequired()) {
        metrics.failure(OrderMetrics.Stage.MANUAL);
        continue;
      }
      try {
        var result = finish(claimed);
        if (result != claimed) continue;
      } catch (RuntimeException failure) {
        // 확정 응답이 없는 예외도 응답 유실과 같은 재시도 경로로 보낸다.
      }
      metrics.failure(OrderMetrics.Stage.RECOVERY);
      try {
        var result =
            store.atomic(
                () -> {
                  Order current = store.order(claimed.id(), true);
                  return persist(current, current.defer(claimed, store.now()));
                });
        if (result.reviewRequired()) metrics.failure(OrderMetrics.Stage.MANUAL);
      } catch (RuntimeException failure) {
        metrics.failure(OrderMetrics.Stage.RESCHEDULE);
      }
    }
  }

  private Order submit(Order intent) {
    // 자동 복구가 시작된 뒤에는 클라이언트 재전송으로 재시도 간격을 우회할 수 없다.
    if (!intent.pending() || intent.recoveryAttempts() != 0) return intent;
    return finish(intent);
  }

  private Order finish(Order requested) {
    // 외부 응답을 기다리는 동안 DB 잠금을 잡지 않고 결과를 반영할 때만 다시 잠근다.
    for (int attempt = 1; attempt <= 2; attempt++) {
      Gateway.Outcome result = gateway.execute(requested, attempt);
      if (result != Gateway.Outcome.UNKNOWN) {
        return store.atomic(
            () -> {
              Order current = store.order(requested.id(), true);
              return persist(current, current.settle(requested, result == Gateway.Outcome.SUCCESS));
            });
      }
    }
    return requested;
  }
}
