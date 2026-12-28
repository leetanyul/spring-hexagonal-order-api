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
    // 타인의 주문이 존재하는지 알 수 없도록 없는 주문과 같은 오류를 반환한다.
    if (!id.equals(owner) && role != Role.ADMIN) throw new Failure(Failure.Code.NOT_FOUND);
  }
}
