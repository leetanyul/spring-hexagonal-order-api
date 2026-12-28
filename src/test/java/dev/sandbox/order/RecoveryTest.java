package dev.sandbox.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.sandbox.order.application.OrderService;
import dev.sandbox.order.application.port.out.Gateway;
import dev.sandbox.order.application.port.out.OrderMetrics;
import dev.sandbox.order.application.port.out.Store;
import dev.sandbox.order.domain.Identity;
import dev.sandbox.order.domain.Order;
import dev.sandbox.order.domain.Product;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class RecoveryTest {
  @Test
  void isolatesExpiryClaimAndDeferralFailuresAndRecoversLostLease() {
    var store = mock(Store.class);
    var gateway = mock(Gateway.class);
    var metrics = mock(OrderMetrics.class);
    var buyer = new Identity(UUID.randomUUID(), Identity.Role.USER);
    var product = new Product(UUID.randomUUID(), "fixture", 1, 1);
    var request =
        new Order.Request(product.id(), 1, UUID.randomUUID(), true, Order.Scenario.SUCCESS);
    var intent = Order.place(buyer, product, request, Instant.EPOCH, Duration.ofMinutes(10));
    var abandoned = Order.place(buyer, product, request, Instant.EPOCH, Duration.ofMinutes(10));
    for (int i = 0; i < 5; i++) abandoned = abandoned.claim(abandoned.nextRecoveryAt());
    UUID broken = UUID.randomUUID(), busy = UUID.randomUUID();
    when(store.atomic(any()))
        .thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get());
    when(store.now()).thenReturn(Instant.EPOCH.plusSeconds(500));
    when(store.overdue()).thenReturn(List.of(broken));
    when(store.order(broken, true)).thenThrow(new IllegalStateException());
    when(store.due()).thenReturn(List.of(broken, busy, intent.id(), abandoned.id()));
    when(store.lockDue(broken)).thenThrow(new IllegalStateException());
    when(store.lockDue(busy)).thenReturn(Optional.empty());
    when(store.lockDue(intent.id())).thenReturn(Optional.of(intent));
    when(store.lockDue(abandoned.id())).thenReturn(Optional.of(abandoned));
    when(gateway.execute(any(), anyInt())).thenReturn(Gateway.Outcome.UNKNOWN);
    when(store.order(intent.id(), true)).thenThrow(new IllegalStateException());
    new OrderService(store, gateway, metrics).recover();
    for (var stage : OrderMetrics.Stage.values()) verify(metrics).failure(stage);
    verify(gateway, times(2)).execute(any(), anyInt());
    verify(store).save(argThat(order -> order.state() == Order.State.PAYMENT_REVIEW), eq(false));
  }

  @Test
  void replayOfLiveReservationDoesNotExtendItsDeadline() {
    var buyer = new Identity(UUID.randomUUID(), Identity.Role.USER);
    var product = new Product(UUID.randomUUID(), "fixture", 1, 1);
    var request =
        new Order.Request(product.id(), 1, UUID.randomUUID(), false, Order.Scenario.SUCCESS);
    var reservation = Order.place(buyer, product, request, Instant.EPOCH, Duration.ofSeconds(45));
    assertThat(reservation.replay(request).expire(Instant.EPOCH.plusSeconds(44)))
        .isSameAs(reservation);
  }
}
