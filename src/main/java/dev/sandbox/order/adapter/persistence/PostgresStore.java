package dev.sandbox.order.adapter.persistence;

import dev.sandbox.order.application.port.out.OrderMetrics;
import dev.sandbox.order.application.port.out.Store;
import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Identity;
import dev.sandbox.order.domain.Order;
import dev.sandbox.order.domain.Product;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
public class PostgresStore implements Store {
  public enum Mode {
    PESSIMISTIC,
    OPTIMISTIC
  }

  private final TransactionTemplate transactions;
  private final EntityManager entities;
  private final JdbcTemplate jdbc;
  private final Mode mode;

  private final Duration ttl;
  private final OrderMetrics metrics;

  public PostgresStore(
      TransactionTemplate transactions,
      EntityManager entities,
      JdbcTemplate jdbc,
      @Value("${orders.stock-mode}") Mode mode,
      @Value("${orders.reservation-ttl}") Duration ttl,
      OrderMetrics metrics) {
    if (ttl.compareTo(Duration.ofSeconds(1)) < 0 || ttl.compareTo(Duration.ofDays(30)) > 0)
      throw new IllegalArgumentException("Invalid reservation TTL");
    this.ttl = ttl;
    this.metrics = metrics;
    this.transactions = transactions;
    this.entities = entities;
    this.jdbc = jdbc;
    this.mode = mode;
  }

  public <T> T atomic(Supplier<T> work) {
    return transactions.execute(status -> work.get());
  }

  public void add(Product product) {
    jdbc.update(
        "insert into products (id,name,unit_price,stock) values (?,?,?,?)",
        product.id(),
        product.name(),
        product.unitPrice(),
        product.stock());
  }

  private record Snapshot(Product product, long version) {}

  private Snapshot snapshot(ResultSet row, int index) throws SQLException {
    return new Snapshot(
        new Product(
            row.getObject("id", UUID.class),
            row.getString("name"),
            row.getLong("unit_price"),
            row.getInt("stock")),
        row.getLong("version"));
  }

  private Snapshot find(UUID id, boolean forUpdate) {
    return jdbc
        .query(
            "select id,name,unit_price,stock,version from products where id=?"
                + (forUpdate ? " for update" : ""),
            this::snapshot,
            id)
        .stream()
        .findFirst()
        .orElseThrow(() -> new Failure(Failure.Code.NOT_FOUND));
  }

  public Product product(UUID id) {
    return find(id, false).product();
  }

  public List<Product> products(int page) {
    return jdbc
        .query(
            "select id,name,unit_price,stock,version from products order by id limit 50 offset ?",
            this::snapshot,
            page * 50)
        .stream()
        .map(Snapshot::product)
        .toList();
  }

  public List<Order> mine(UUID owner, int page) {
    return entities
        .createQuery(
            "select o from OrderRow o where o.userId=:owner order by o.createdAt desc,o.id desc",
            OrderRow.class)
        .setParameter("owner", owner)
        .setFirstResult(page * 50)
        .setMaxResults(50)
        .getResultList()
        .stream()
        .map(OrderRow::domain)
        .toList();
  }

  public Optional<Order> lockRequest(UUID owner, UUID key) {
    // 아직 주문 행이 없는 첫 요청도 직렬화한다. 해시 충돌 시에는 대기만 늘어난다.
    jdbc.query(
        "select pg_advisory_xact_lock(hashtextextended(?,0))",
        rs -> {
          rs.next();
          return true;
        },
        owner.toString() + key);
    return entities
        .createQuery(
            "select o from OrderRow o where o.userId=:owner and o.requestKey=:key", OrderRow.class)
        .setParameter("owner", owner)
        .setParameter("key", key)
        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
        .getResultList()
        .stream()
        .findFirst()
        .map(OrderRow::domain);
  }

  public Order reserve(Identity buyer, Order.Request request) {
    for (int attempt = 0; attempt < 2; attempt++) {
      // 버전이 바뀌어도 재고가 남을 수 있다. 충돌 후 한 번만 행을 잠가 다시 판단한다.
      Snapshot current = find(request.productId(), mode == Mode.PESSIMISTIC || attempt > 0);
      current.product().quote(request.quantity());
      int rows =
          jdbc.update(
              "update products set stock=stock-?,version=version+1,updated_at=clock_timestamp() where id=? and version=? and stock>=?",
              request.quantity(),
              request.productId(),
              current.version(),
              request.quantity());
      if (rows == 1) {
        var order = Order.place(buyer, current.product(), request, now(), ttl);
        entities.persist(new OrderRow(order));
        return order;
      }
      metrics.stock(OrderMetrics.Stock.CONFLICT);
    }
    throw new Failure(Failure.Code.UNAVAILABLE);
  }

  public Order order(UUID id, boolean lock) {
    OrderRow row =
        lock
            ? entities.find(OrderRow.class, id, LockModeType.PESSIMISTIC_WRITE)
            : entities.find(OrderRow.class, id);
    if (row == null) throw new Failure(Failure.Code.NOT_FOUND);
    return row.domain();
  }

  public void save(Order order, boolean releaseStock) {
    OrderRow row = entities.find(OrderRow.class, order.id());
    row.update(order, Instant.now());
    if (releaseStock)
      jdbc.update(
          "update products set stock=stock+?,version=version+1,updated_at=clock_timestamp() where id=?",
          order.quantity(),
          order.productId());
  }

  public Instant now() {
    return jdbc.queryForObject("select clock_timestamp()", Timestamp.class).toInstant();
  }

  public List<UUID> due() {
    // 오래된 실패 건이 쌓여도 최근 대상에 20자리를 남긴다. 두 범위의 중복은 UNION으로 제거한다.
    return jdbc.queryForList(
        """
        select id from (
          (select id,next_recovery_at from orders where state in ('PAYING','REFUNDING')
            and next_recovery_at<=statement_timestamp() order by next_recovery_at,id limit 80)
          union
          (select id,next_recovery_at from orders where state in ('PAYING','REFUNDING')
            and next_recovery_at<=statement_timestamp() order by next_recovery_at desc,id desc limit 20)
        ) candidates order by next_recovery_at,id
        """,
        UUID.class);
  }

  public Optional<Order> lockDue(UUID id) {
    // 후보 조회 이후 다른 인스턴스가 선점한 주문은 기다리지 않고 건너뛴다.
    List<?> rows =
        entities
            .createNativeQuery(
                """
        select * from orders where id=:id and state in ('PAYING','REFUNDING')
          and next_recovery_at<=statement_timestamp() for update skip locked
        """,
                OrderRow.class)
            .setParameter("id", id)
            .getResultList();
    return rows.stream().map(OrderRow.class::cast).map(OrderRow::domain).findFirst();
  }

  public List<UUID> overdue() {
    return jdbc.queryForList(
        """
        select id from orders where state='RESERVED' and expires_at <= statement_timestamp()
        order by expires_at,id limit 100
        """,
        UUID.class);
  }

  public long backlog() {
    return jdbc.queryForObject(
        "select count(*) from orders where state in ('PAYING','REFUNDING') and next_recovery_at <= statement_timestamp()",
        Long.class);
  }

  public List<Order> reviews(int page) {
    List<?> rows =
        entities
            .createNativeQuery(
                "select * from orders where state in ('PAYMENT_REVIEW','REFUND_REVIEW') order by updated_at,id",
                OrderRow.class)
            .setFirstResult(page * 50)
            .setMaxResults(50)
            .getResultList();
    return rows.stream().map(OrderRow.class::cast).map(OrderRow::domain).toList();
  }
}
