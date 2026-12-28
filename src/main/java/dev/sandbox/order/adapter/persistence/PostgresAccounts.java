package dev.sandbox.order.adapter.persistence;

import dev.sandbox.order.application.port.out.Accounts;
import dev.sandbox.order.domain.Identity;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Repository;

@Repository
public class PostgresAccounts implements Accounts {
  private final JdbcTemplate jdbc;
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
    return encoder.encode(password);
  }

  public boolean matches(String password, String hash) {
    return encoder.matches(password, hash);
  }
}
