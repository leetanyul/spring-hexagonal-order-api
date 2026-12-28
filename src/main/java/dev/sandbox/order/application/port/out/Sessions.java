package dev.sandbox.order.application.port.out;

import dev.sandbox.order.application.port.in.Authentication.Principal;
import dev.sandbox.order.application.port.in.Authentication.Tokens;
import dev.sandbox.order.domain.Identity;

public interface Sessions {
  void admit(String email);

  void clearFailures(String email);

  Tokens open(Identity identity);

  Tokens rotate(String token);

  Principal access(String token);

  void close(Principal principal);
}
