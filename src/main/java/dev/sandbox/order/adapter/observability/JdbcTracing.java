package dev.sandbox.order.adapter.observability;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import java.util.List;
import javax.sql.DataSource;
import net.ttddyy.dsproxy.ExecutionInfo;
import net.ttddyy.dsproxy.QueryInfo;
import net.ttddyy.dsproxy.listener.QueryExecutionListener;
import net.ttddyy.dsproxy.support.ProxyDataSourceBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "orders.apm.enabled", havingValue = "true")
final class JdbcTracing implements BeanPostProcessor, QueryExecutionListener {
  private static final String SPAN_KEY = JdbcTracing.class.getName();
  private final ObjectProvider<OrderTracing> tracing;

  JdbcTracing(ObjectProvider<OrderTracing> tracing) {
    this.tracing = tracing;
  }

  @Override
  public Object postProcessAfterInitialization(Object bean, String name) {
    if ("dataSource".equals(name) && bean instanceof DataSource dataSource) {
      return ProxyDataSourceBuilder.create(dataSource).listener(this).build();
    }
    return bean;
  }

  @Override
  public void beforeQuery(ExecutionInfo execution, List<QueryInfo> queries) {
    if (!Span.current().isRecording()) return;
    String name = queries.size() == 1 ? operation(queries.get(0).getQuery()) : "JDBC batch";
    execution.addCustomValue(SPAN_KEY, tracing.getObject().database(name));
  }

  // SQL을 그대로 붙이거나 바인딩 값을 읽지 않고 고정된 이름만 전송한다.
  private static String operation(String sql) {
    if (sql == null) return "JDBC";
    String statement = sql.stripLeading();
    if (statement.startsWith("update products set stock=stock-")) return "UPDATE products reserve";
    if (statement.startsWith("update products set stock=stock+")) return "UPDATE products release";
    if (statement.startsWith("update orders ")) return "UPDATE orders";
    if (statement.startsWith("insert into orders ")) return "INSERT orders";
    if (statement.startsWith("insert into payments")) return "INSERT payments";
    if (statement.startsWith("select ")) return "SELECT";
    if (statement.startsWith("insert ")) return "INSERT";
    return "JDBC";
  }

  @Override
  public void afterQuery(ExecutionInfo execution, List<QueryInfo> queries) {
    Span span = execution.getCustomValue(SPAN_KEY, Span.class);
    if (span == null) return;
    if (!execution.isSuccess()) span.setStatus(StatusCode.ERROR);
    span.end();
  }
}
