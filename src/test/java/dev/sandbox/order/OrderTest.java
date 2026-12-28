package dev.sandbox.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.sandbox.order.application.port.in.Authentication;
import dev.sandbox.order.application.port.out.Accounts;
import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Identity;
import dev.sandbox.order.domain.Order;
import dev.sandbox.order.domain.Product;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OrderTest {
  private final Product product = new Product(UUID.randomUUID(), "beans", 1_000_000_000, 1000);
  private final Identity buyer = new Identity(UUID.randomUUID(), Identity.Role.USER);
  private final Order.Request request =
      new Order.Request(product.id(), 1000, UUID.randomUUID(), false, Order.Scenario.SUCCESS);
  private final Order order =
      Order.place(buyer, product, request, Instant.EPOCH, Duration.ofMinutes(1));

  @Test
  void accountAndSessionRepresentationsDoNotExposeValues() {
    var marker = UUID.randomUUID().toString();
    var account = new Accounts.Account(buyer, marker);
    var session = new Authentication.Tokens(marker, marker, 60);
    assertThat(List.of(account.toString(), session.toString()))
        .allMatch(text -> text.contains("redacted") && !text.contains(marker));
  }

  @Test
  void invalidCatalogEntriesAreRejected() {
    UUID id = UUID.randomUUID();
    assertThatThrownBy(() -> new Product(id, "x".repeat(101), 1, 0)).hasMessage("INVALID_INPUT");
    assertThatThrownBy(() -> new Product(null, "item", 1, 0)).hasMessage("INVALID_INPUT");
    assertThatThrownBy(() -> new Product(id, null, 1, 0)).hasMessage("INVALID_INPUT");
    assertThatThrownBy(() -> new Product(id, " ", 1, 0)).hasMessage("INVALID_INPUT");
    assertThatThrownBy(() -> new Product(id, "item", 0, 0)).hasMessage("INVALID_INPUT");
    assertThatThrownBy(() -> new Product(id, "item", 1_000_000_001L, 0))
        .hasMessage("INVALID_INPUT");
    assertThatThrownBy(() -> new Product(id, "item", 1, -1)).hasMessage("INVALID_INPUT");
    assertThatThrownBy(() -> new Product(id, "item", 1, 1_000_000_001)).hasMessage("INVALID_INPUT");
  }

  @Test
  void integerMoneyAndReplay() {
    assertThat(order.amount()).isEqualTo(1_000_000_000_000L);
    assertThat(order.replay(request)).isSameAs(order);
    assertThatThrownBy(
            () ->
                order.replay(
                    new Order.Request(
                        product.id(), 1, request.requestKey(), false, request.scenario())))
        .hasMessage("IDEMPOTENCY_CONFLICT");
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 0, 1001, Integer.MAX_VALUE})
  void invalidQuantity(int quantity) {
    assertThatThrownBy(() -> product.quote(quantity)).isInstanceOf(Failure.class);
  }

  @Test
  void cannotReleaseTwice() {
    var cancelled = order.act(Order.Action.CANCEL, Instant.EPOCH);
    assertThat(cancelled.act(Order.Action.CANCEL, Instant.EPOCH)).isSameAs(cancelled);
    assertThatThrownBy(() -> cancelled.act(Order.Action.PAY, Instant.EPOCH))
        .hasMessage("INVALID_TRANSITION");
  }

  @Test
  void latePaymentCannotReverseRefund() {
    var paying = order.act(Order.Action.PAY, Instant.EPOCH);
    assertThatThrownBy(() -> paying.act(Order.Action.CANCEL, Instant.EPOCH))
        .hasMessage("INVALID_TRANSITION");
    var refunding = paying.settle(paying, true).act(Order.Action.REFUND, Instant.EPOCH);
    assertThat(refunding.settle(paying, true)).isSameAs(refunding);
    var rejected = refunding.settle(refunding, false);
    assertThat(rejected.state()).isEqualTo(Order.State.REFUND_DECLINED);
    assertThat(rejected.releasesStock()).isFalse();
    assertThat(rejected.settle(refunding, true)).isSameAs(rejected);
    assertThat(refunding.settle(refunding, true).state()).isEqualTo(Order.State.REFUNDED);
  }

  @Test
  void declineIsFinal() {
    var paying = order.act(Order.Action.PAY, Instant.EPOCH);
    var declined = paying.settle(paying, false);
    assertThat(declined.act(Order.Action.PAY, Instant.EPOCH)).isSameAs(declined);
    assertThatThrownBy(() -> declined.act(Order.Action.REFUND, Instant.EPOCH))
        .hasMessage("INVALID_TRANSITION");
  }

  @Test
  void deadlineIsExclusiveAndDoesNotAffectUncertainCharges() {
    var deadline = order.expiresAt();
    assertThat(order.expire(deadline.minusNanos(1))).isSameAs(order);
    var paying = order.act(Order.Action.PAY, deadline.minusNanos(1));
    assertThat(paying.expire(deadline)).isSameAs(paying);
    assertThat(order.act(Order.Action.PAY, deadline).state()).isEqualTo(Order.State.EXPIRED);
    assertThat(order.act(Order.Action.CANCEL, deadline.plusSeconds(1)).state())
        .isEqualTo(Order.State.EXPIRED);
    assertThatThrownBy(() -> order.requeue(deadline)).hasMessage("INVALID_TRANSITION");
    assertThatThrownBy(() -> Order.place(buyer, product, request, Instant.EPOCH, Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void onlyCurrentRecoveryCanApplyResultAndLostWorkerEventuallyRequiresReview() {
    var paying = order.act(Order.Action.PAY, Instant.EPOCH);
    var worker = paying.claim(paying.nextRecoveryAt());
    assertThat(worker.claim(Instant.EPOCH)).isSameAs(worker);
    var other = worker.claim(worker.nextRecoveryAt());
    assertThat(other.settle(worker, true)).isSameAs(other);
    assertThat(other.defer(worker, Instant.EPOCH)).isSameAs(other);
    assertThat(other.settle(other, true).state()).isEqualTo(Order.State.PAID);
    var failed = other.defer(other, Instant.EPOCH);
    assertThat(failed.nextRecoveryAt()).isEqualTo(Instant.EPOCH.plusSeconds(30));
    assertThat(failed.defer(failed, Instant.EPOCH)).isSameAs(failed);
    while (failed.pending()) failed = failed.claim(failed.nextRecoveryAt());
    assertThat(failed.state()).isEqualTo(Order.State.PAYMENT_REVIEW);
    assertThat(failed.recoveryAttempts()).isEqualTo(5);
    assertThat(failed.act(Order.Action.PAY, Instant.EPOCH)).isSameAs(failed);
    assertThat(failed.requeue(Instant.EPOCH).recoveryAttempts()).isZero();
  }
}
