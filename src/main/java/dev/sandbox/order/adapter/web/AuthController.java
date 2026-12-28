package dev.sandbox.order.adapter.web;

import dev.sandbox.order.application.port.in.Authentication;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class AuthController {
  record Credentials(
      @NotBlank @Email @Size(max = 254) String email,
      @NotBlank @Size(min = 12, max = 128) String password) {
    @Override
    public String toString() {
      return "Credentials[redacted]";
    }
  }

  record Refresh(@NotBlank @Size(max = 2048) String refreshToken) {
    @Override
    public String toString() {
      return "Refresh[redacted]";
    }
  }

  record Registered(UUID id) {}

  private final Authentication auth;

  AuthController(Authentication auth) {
    this.auth = auth;
  }

  @SecurityRequirements
  @PostMapping("/users")
  @ResponseStatus(HttpStatus.CREATED)
  Registered register(@Valid @RequestBody Credentials request) {
    return new Registered(auth.register(request.email(), request.password()));
  }

  @SecurityRequirements
  @PostMapping("/sessions")
  Authentication.Tokens login(@Valid @RequestBody Credentials request) {
    return auth.login(request.email(), request.password());
  }

  @SecurityRequirements
  @PostMapping("/sessions/refresh")
  Authentication.Tokens refresh(@Valid @RequestBody Refresh request) {
    return auth.refresh(request.refreshToken());
  }

  @DeleteMapping("/sessions/current")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void logout(@AuthenticationPrincipal Authentication.Principal principal) {
    auth.logout(principal);
  }
}
