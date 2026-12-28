package dev.sandbox.order.adapter.persistence;

import dev.sandbox.order.application.port.out.Store;
import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Identity;
import dev.sandbox.order.domain.Order;
import dev.sandbox.order.domain.Product;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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

  public PostgresStore(
      TransactionTemplate transactions,
      EntityManager entities,
      JdbcTemplate jdbc,
      @Value("${orders.stock-mode}") Mode mode) {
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
        .getResultList()
        .stream()
        .findFirst()
        .map(OrderRow::domain);
  }

  public Order reserve(Identity buyer, Order.Request request) {
    for (int attempt = 0; attempt < 128; attempt++) {
      Snapshot current = find(request.productId(), mode == Mode.PESSIMISTIC);
      Order order =
          Order.place(
              buyer, current.product(), request, Instant.now().truncatedTo(ChronoUnit.MICROS));
      int rows =
          jdbc.update(
              "update products set stock=stock-?,version=version+1,updated_at=clock_timestamp() where id=? and version=? and stock>=?",
              request.quantity(),
              order.productId(),
              current.version(),
              request.quantity());
      if (rows == 1) {
        entities.persist(new OrderRow(order));
        return order;
      }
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
    row.state = order.state();
    row.updatedAt = Instant.now();
    if (releaseStock)
      jdbc.update(
          "update products set stock=stock+?,version=version+1,updated_at=clock_timestamp() where id=?",
          order.quantity(),
          order.productId());
  }

  public List<Order> pending() {
    return entities
        .createQuery(
            "select o from OrderRow o where o.state in (:states) and o.updatedAt < :deadline order by o.updatedAt",
            OrderRow.class)
        .setParameter("states", List.of(Order.State.PAYING, Order.State.REFUNDING))
        .setParameter("deadline", Instant.now().minusSeconds(5))
        .setMaxResults(100)
        .getResultList()
        .stream()
        .map(OrderRow::domain)
        .toList();
  }
}
