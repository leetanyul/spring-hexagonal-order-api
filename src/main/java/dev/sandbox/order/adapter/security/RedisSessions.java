package dev.sandbox.order.adapter.security;

import dev.sandbox.order.application.port.in.Authentication.Principal;
import dev.sandbox.order.application.port.in.Authentication.Tokens;
import dev.sandbox.order.application.port.out.Sessions;
import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Identity;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class RedisSessions implements Sessions {
  private static final DefaultRedisScript<Long> ATTEMPT =
      new DefaultRedisScript<>(
          """
  local count = redis.call('INCR', KEYS[1])
  if count == 1 then redis.call('EXPIRE', KEYS[1], 300) end
  return count
  """,
          Long.class);
  private static final DefaultRedisScript<Long> ROTATE =
      new DefaultRedisScript<>(
          """
  local current = redis.call('GET', KEYS[1])
  if not current then return 0 end
  if current ~= ARGV[1] then
    redis.call('DEL', KEYS[1])
    return 0
  end
  redis.call('SET', KEYS[1], ARGV[2], 'KEEPTTL')
  return 1
  """,
          Long.class);
  private final StringRedisTemplate redis;
  private final SignedTokens tokens;
  private final String prefix;

  public RedisSessions(
      StringRedisTemplate redis,
      SignedTokens tokens,
      @Value("${orders.redis-prefix}") String prefix) {
    this.redis = redis;
    this.tokens = tokens;
    this.prefix = prefix;
  }

  private String key(Principal principal) {
    return prefix + "session:" + principal.sessionId();
  }

  private String loginKey(String email) {
    return prefix + "login:" + UUID.nameUUIDFromBytes(email.getBytes(StandardCharsets.UTF_8));
  }

  public void admit(String email) {
    Long count = redis.execute(ATTEMPT, List.of(loginKey(email)));
    if (count == null || count > 5) throw new Failure(Failure.Code.LOGIN_LIMIT);
  }

  public void clearFailures(String email) {
    redis.delete(loginKey(email));
  }

  public Tokens open(Identity identity) {
    Principal principal = new Principal(identity, UUID.randomUUID());
    String id = UUID.randomUUID().toString();
    Tokens pair = tokens.issue(principal, id);
    redis.opsForValue().set(key(principal), id, Duration.ofSeconds(SignedTokens.SESSION_SECONDS));
    return pair;
  }

  public Tokens rotate(String token) {
    var previous = tokens.parse(token, "refresh");
    String next = UUID.randomUUID().toString();
    Tokens pair = tokens.issue(previous.principal(), next);
    // 이전 갱신 토큰이 다시 쓰이면 새 토큰까지 무효화하도록 세션 전체를 폐기한다.
    Long changed =
        redis.execute(ROTATE, List.of(key(previous.principal())), previous.tokenId(), next);
    if (!Long.valueOf(1).equals(changed)) throw new Failure(Failure.Code.INVALID_CREDENTIALS);
    return pair;
  }

  public Principal access(String token) {
    var principal = tokens.parse(token, "access").principal();
    if (!Boolean.TRUE.equals(redis.hasKey(key(principal))))
      throw new Failure(Failure.Code.INVALID_CREDENTIALS);
    return principal;
  }

  public void close(Principal principal) {
    redis.delete(key(principal));
  }
}
