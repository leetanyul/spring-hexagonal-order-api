package dev.sandbox.order.adapter.security;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import dev.sandbox.order.domain.Failure;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

class SignedTokensTest {
  @ParameterizedTest
  @ValueSource(
      strings = {
        "issuer",
        "audience",
        "expired",
        "noExpiration",
        "signature",
        "algorithm",
        "purpose"
      })
  void rejectsInvalidClaims(String field) {
    String key = UUID.randomUUID().toString() + UUID.randomUUID();
    var verifier = new SignedTokens(key);
    String signingKey = field.equals("signature") ? UUID.randomUUID().toString() : key;
    boolean alternate = field.equals("algorithm");
    var encoder =
        new NimbusJwtEncoder(
            new ImmutableSecret<>(
                new SecretKeySpec(
                    signingKey.getBytes(StandardCharsets.UTF_8),
                    alternate ? "HmacSHA512" : "HmacSHA256")));
    var claims =
        JwtClaimsSet.builder()
            .issuer(field.equals("issuer") ? "another" : "sandbox-order")
            .audience(List.of(field.equals("audience") ? "another" : "order-api"))
            .subject(UUID.randomUUID().toString())
            .id(UUID.randomUUID().toString())
            .claim("role", "USER")
            .claim("sid", UUID.randomUUID().toString())
            .claim("purpose", field.equals("purpose") ? "refresh" : "access")
            .issuedAt(Instant.now().minusSeconds(90));
    if (!field.equals("noExpiration"))
      claims.expiresAt(Instant.now().plusSeconds(field.equals("expired") ? -30 : 30));
    String token =
        encoder
            .encode(
                JwtEncoderParameters.from(
                    JwsHeader.with(alternate ? MacAlgorithm.HS512 : MacAlgorithm.HS256).build(),
                    claims.build()))
            .getTokenValue();
    assertThatThrownBy(() -> verifier.parse(token, "access")).isInstanceOf(Failure.class);
  }
}
