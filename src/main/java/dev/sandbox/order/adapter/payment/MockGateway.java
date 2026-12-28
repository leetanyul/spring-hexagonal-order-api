package dev.sandbox.order.adapter.payment;

import dev.sandbox.order.application.port.out.Gateway;
import dev.sandbox.order.domain.Order;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class MockGateway implements Gateway {
  private final JdbcTemplate ledger;

  public MockGateway(JdbcTemplate ledger) {
    this.ledger = ledger;
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Outcome execute(Order order, int attempt) {
    if (order.scenario() == Order.Scenario.RETRY_ONCE && attempt == 1) return Outcome.UNKNOWN;
    if (order.scenario() == Order.Scenario.SLOW) {
      try {
        Thread.sleep(250);
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        return Outcome.UNKNOWN;
      }
    }
    String operation = order.state() == Order.State.PAYING ? "CHARGE" : "REFUND";
    Outcome outcome =
        order.scenario() == Order.Scenario.DECLINE ? Outcome.DECLINED : Outcome.SUCCESS;
    int inserted =
        ledger.update(
            "insert into payments(id,order_id,operation,amount,outcome) values(?,?,?,?,?) on conflict (order_id,operation) do nothing",
            UUID.randomUUID(),
            order.id(),
            operation,
            order.amount(),
            outcome.name());
    if (inserted == 0)
      return Outcome.valueOf(
          ledger.queryForObject(
              "select outcome from payments where order_id=? and operation=?",
              String.class,
              order.id(),
              operation));
    return order.scenario() == Order.Scenario.TIMEOUT_AFTER_COMMIT ? Outcome.UNKNOWN : outcome;
  }
}
