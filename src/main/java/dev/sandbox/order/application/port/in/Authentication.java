package dev.sandbox.order.application.port.in;

import dev.sandbox.order.domain.Identity;
import java.util.UUID;

public interface Authentication {
  record Principal(Identity identity, UUID sessionId) {}

  record Tokens(String accessToken, String refreshToken, long expiresIn) {
    @Override
    public String toString() {
      return "Tokens[redacted]";
    }
  }

  UUID register(String email, String password);

  Tokens login(String email, String password);

  Tokens refresh(String refreshToken);

  Principal verify(String accessToken);

  void logout(Principal principal);
}
