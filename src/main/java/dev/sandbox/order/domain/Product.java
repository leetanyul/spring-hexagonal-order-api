package dev.sandbox.order.domain;

import java.util.UUID;

public record Product(UUID id, String name, long unitPrice, int stock) {
  public Product {
    if (id == null
        || name == null
        || name.isBlank()
        || name.length() > 100
        || unitPrice < 1
        || unitPrice > 1_000_000_000L
        || stock < 0
        || stock > 1_000_000_000) throw new Failure(Failure.Code.INVALID_INPUT);
  }

  public long quote(int quantity) {
    if (quantity < 1 || quantity > 1000) throw new Failure(Failure.Code.INVALID_INPUT);
    if (stock < quantity) throw new Failure(Failure.Code.OUT_OF_STOCK);
    return Math.multiplyExact(unitPrice, quantity);
  }
}
