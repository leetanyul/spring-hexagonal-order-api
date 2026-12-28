package dev.sandbox.order.adapter.security;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import dev.sandbox.order.application.port.in.Authentication.Principal;
import dev.sandbox.order.application.port.in.Authentication.Tokens;
import dev.sandbox.order.domain.Failure;
import dev.sandbox.order.domain.Identity;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;

@Component
public class SignedTokens {
  static final long SESSION_SECONDS = 604800;
  private static final long ACCESS_SECONDS = 900;
  private static final String ISSUER = "sandbox-order";
  private static final String AUDIENCE = "order-api";
  private final NimbusJwtDecoder decoder;
  private final NimbusJwtEncoder encoder;

  public SignedTokens(@Value("${orders.jwt-secret}") String secret) {
    byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
    if (bytes.length < 32) throw new IllegalStateException("JWT_SECRET requires at least 32 bytes");
    var key = new SecretKeySpec(bytes, "HmacSHA256");
    decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
    decoder.setJwtValidator(
        new DelegatingOAuth2TokenValidator<>(
            new JwtTimestampValidator(Duration.ZERO), new JwtIssuerValidator(ISSUER)));
    encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
  }

  record Verified(Principal principal, String tokenId) {}

  Verified parse(String token, String purpose) {
    try {
      var jwt = decoder.decode(token);
      if (jwt.getExpiresAt() == null
          || !jwt.getExpiresAt().isAfter(Instant.now())
          || jwt.getAudience() == null
          || !jwt.getAudience().contains(AUDIENCE)
          || !purpose.equals(jwt.getClaimAsString("purpose")))
        throw new Failure(Failure.Code.INVALID_CREDENTIALS);
      var user =
          new Identity(
              UUID.fromString(jwt.getSubject()),
              Identity.Role.valueOf(jwt.getClaimAsString("role")));
      return new Verified(
          new Principal(user, UUID.fromString(jwt.getClaimAsString("sid"))),
          UUID.fromString(jwt.getId()).toString());
    } catch (RuntimeException invalid) {
      throw new Failure(Failure.Code.INVALID_CREDENTIALS);
    }
  }

  Tokens issue(Principal principal, String refreshId) {
    return new Tokens(
        sign(principal, "access", UUID.randomUUID().toString(), ACCESS_SECONDS),
        sign(principal, "refresh", refreshId, SESSION_SECONDS),
        ACCESS_SECONDS);
  }

  private String sign(Principal principal, String purpose, String id, long lifetime) {
    Instant now = Instant.now();
    var claims =
        JwtClaimsSet.builder()
            .issuer(ISSUER)
            .audience(List.of(AUDIENCE))
            .subject(principal.identity().id().toString())
            .id(id)
            .claim("purpose", purpose)
            .claim("role", principal.identity().role().name())
            .claim("sid", principal.sessionId().toString())
            .issuedAt(now)
            .expiresAt(now.plusSeconds(lifetime))
            .build();
    return encoder
        .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
        .getTokenValue();
  }
}
