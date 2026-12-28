package dev.sandbox.order.application;

import dev.sandbox.order.application.port.in.Authentication;
import dev.sandbox.order.application.port.out.Accounts;
import dev.sandbox.order.application.port.out.Sessions;
import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Identity;
import java.util.Locale;
import java.util.UUID;

public final class AuthService implements Authentication {
  private final Accounts accounts;
  private final Sessions sessions;
  private final String dummy;

  public AuthService(Accounts accounts, Sessions sessions) {
    this.accounts = accounts;
    this.sessions = sessions;
    this.dummy = accounts.hash(UUID.randomUUID().toString());
  }

  public UUID register(String email, String password) {
    Identity identity = new Identity(UUID.randomUUID(), Identity.Role.USER);
    if (!accounts.create(email.toLowerCase(Locale.ROOT), identity, accounts.hash(password)))
      throw new Failure(Failure.Code.ACCOUNT_EXISTS);
    return identity.id();
  }

  public Tokens login(String email, String password) {
    String normalized = email.toLowerCase(Locale.ROOT);
    sessions.admit(normalized);
    var account = accounts.find(normalized);
    // 응답 시간으로 가입 여부를 추측하기 어렵도록 계정이 없어도 비밀번호를 임시 해시와 대조한다.
    if (!accounts.matches(password, account.map(Accounts.Account::hash).orElse(dummy))
        || account.isEmpty()) throw new Failure(Failure.Code.INVALID_CREDENTIALS);
    sessions.clearFailures(normalized);
    return sessions.open(account.get().identity());
  }

  public Tokens refresh(String refreshToken) {
    return sessions.rotate(refreshToken);
  }

  public Principal verify(String accessToken) {
    return sessions.access(accessToken);
  }

  public void logout(Principal principal) {
    sessions.close(principal);
  }
}
