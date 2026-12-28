package dev.sandbox.order.adapter.persistence;

import dev.sandbox.order.application.port.out.Accounts;
import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Identity;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Repository;

@Repository
public class PostgresAccounts implements Accounts {
  private final JdbcTemplate jdbc;
  private final Semaphore capacity = new Semaphore(4);

  // 동시에 메모리 집약적인 해시 작업이 몰려도 요청 스레드 전체가 메모리를 점유하지 않게 한다.
  private <T> T bounded(Supplier<T> operation) {
    if (!capacity.tryAcquire()) throw new Failure(Failure.Code.UNAVAILABLE);
    try {
      return operation.get();
    } finally {
      capacity.release();
    }
  }

  private final Argon2PasswordEncoder encoder = new Argon2PasswordEncoder(16, 32, 1, 19456, 2);

  public PostgresAccounts(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public boolean create(String email, Identity user, String hash) {
    return jdbc.update(
            "insert into users(id,email,password_hash,role) values(?,?,?,?) on conflict (email) do nothing",
            user.id(),
            email,
            hash,
            user.role().name())
        == 1;
  }

  public Optional<Account> find(String email) {
    return jdbc
        .query(
            "select id,role,password_hash from users where email=?",
            (row, index) ->
                new Account(
                    new Identity(
                        row.getObject(1, UUID.class), Identity.Role.valueOf(row.getString(2))),
                    row.getString(3)),
            email)
        .stream()
        .findFirst();
  }

  public String hash(String password) {
    return bounded(() -> encoder.encode(password));
  }

  public boolean matches(String password, String hash) {
    return bounded(() -> encoder.matches(password, hash));
  }
}
