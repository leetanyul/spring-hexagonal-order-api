package dev.sandbox.order.application.port.out;

import dev.sandbox.order.domain.Identity;
import java.util.Optional;

public interface Accounts {
  record Account(Identity identity, String hash) {
    @Override
    public String toString() {
      return "Account[redacted]";
    }
  }

  boolean create(String email, Identity user, String hash);

  Optional<Account> find(String email);

  String hash(String password);

  boolean matches(String password, String hash);
}
