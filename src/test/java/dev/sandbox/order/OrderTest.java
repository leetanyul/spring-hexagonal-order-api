package dev.sandbox.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Identity;
import dev.sandbox.order.domain.Order;
import dev.sandbox.order.domain.Product;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OrderTest {
  private final Product product = new Product(UUID.randomUUID(), "beans", 1_000_000_000, 1000);
  private final Identity buyer = new Identity(UUID.randomUUID(), Identity.Role.USER);
  private final Order.Request request =
      new Order.Request(product.id(), 1000, UUID.randomUUID(), false, Order.Scenario.SUCCESS);
  private final Order order = Order.place(buyer, product, request, Instant.now());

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
    var cancelled = order.act(Order.Action.CANCEL);
    assertThat(cancelled.act(Order.Action.CANCEL)).isSameAs(cancelled);
    assertThatThrownBy(() -> cancelled.act(Order.Action.PAY)).hasMessage("INVALID_TRANSITION");
  }

  @Test
  void latePaymentCannotReverseRefund() {
    var paying = order.act(Order.Action.PAY);
    assertThatThrownBy(() -> paying.act(Order.Action.CANCEL)).hasMessage("INVALID_TRANSITION");
    var refunding = paying.settle(Order.State.PAYING, true).act(Order.Action.REFUND);
    assertThat(refunding.settle(Order.State.PAYING, true)).isSameAs(refunding);
    assertThat(refunding.settle(Order.State.REFUNDING, false)).isSameAs(refunding);
    assertThat(refunding.settle(Order.State.REFUNDING, true).state())
        .isEqualTo(Order.State.REFUNDED);
  }

  @Test
  void declineIsFinal() {
    var declined = order.act(Order.Action.PAY).settle(Order.State.PAYING, false);
    assertThat(declined.act(Order.Action.PAY)).isSameAs(declined);
    assertThatThrownBy(() -> declined.act(Order.Action.REFUND)).hasMessage("INVALID_TRANSITION");
  }
}
