package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;

/**
 * The identity of one temporal adjacency: an inner relationship table, one of its stored
 * directions, and the relationship property column it orders by. The physical extend carries it as
 * planned, and the {@link TemporalAdjacencyStore} keys its slots by it.
 *
 * <p>Lifetime: immutable plan value ({@code IMMUTABLE_PLAN}).
 *
 * @param relTableId the inner relationship table's catalog identifier
 * @param direction the stored direction whose CSR the structure orders
 * @param propertyColumnId the relationship column, at least 2 (column 0 is the neighbor ID, column
 *     1 the relationship ID)
 */
public record TemporalAdjacencyKey(long relTableId, RelDirection direction, int propertyColumnId) {

  public TemporalAdjacencyKey {
    if (direction == null) {
      throw new IllegalArgumentException("direction");
    }
    if (propertyColumnId < 2) {
      throw new IllegalArgumentException(
          "a temporal adjacency orders by a relationship property column, not column "
              + propertyColumnId);
    }
  }
}
