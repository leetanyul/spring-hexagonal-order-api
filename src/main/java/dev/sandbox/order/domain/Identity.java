package dev.sandbox.order.domain;

import java.util.UUID;

public record Identity(UUID id, Role role) {
  public enum Role {
    USER,
    ADMIN
  }

  public void requireAdmin() {
    if (role != Role.ADMIN) throw new Failure(Failure.Code.FORBIDDEN);
  }

  public void requireOwner(UUID owner) {
    if (!id.equals(owner) && role != Role.ADMIN) throw new Failure(Failure.Code.NOT_FOUND);
  }
}
