package dev.sandbox.order.adapter.payment;

import dev.sandbox.order.adapter.observability.OrderTracing;
import dev.sandbox.order.application.port.out.Gateway;
import dev.sandbox.order.domain.Order;
import io.opentelemetry.api.trace.StatusCode;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class MockGateway implements Gateway {
  private final JdbcTemplate ledger;
  private final OrderTracing tracing;

  public MockGateway(JdbcTemplate ledger, OrderTracing tracing) {
    this.tracing = tracing;
    this.ledger = ledger;
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Outcome execute(Order order, int attempt) {
    String operation = order.state() == Order.State.PAYING ? "CHARGE" : "REFUND";
    long start = System.nanoTime();
    var span = tracing.payment(operation, attempt);
    try (var scope = span.makeCurrent()) {
      Outcome result = process(order, attempt, operation);
      span.setAttribute("payment.outcome", result.name());
      return result;
    } catch (RuntimeException failure) {
      span.setStatus(StatusCode.ERROR);
      throw failure;
    } finally {
      span.end();
      tracing.paymentTime(operation, System.nanoTime() - start);
    }
  }

  private Outcome process(Order order, int attempt, String operation) {
    if (order.scenario() == Order.Scenario.RETRY_ONCE && attempt == 1) return Outcome.UNKNOWN;
    if (order.scenario() == Order.Scenario.SLOW) {
      try {
        Thread.sleep(250);
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        return Outcome.UNKNOWN;
      }
    }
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
    // 승인이나 환불을 재시도할 때는 첫 응답이 유실됐더라도 원장에 기록된 결과를 돌려준다.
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
