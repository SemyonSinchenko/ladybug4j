package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.processor.KeyHashSchema;
import java.util.List;

/**
 * The validated description of one generated operator stage (change 136): the operator kind and its
 * key schema. It is lowered after physical mapping from the operator's admitted key types and never
 * changes the plan. Nullability, flatness and selection are batch facts the stage reads per batch,
 * so they are not part of it.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 *
 * @param kind the operator kind the stage serves
 * @param keys the scalar key types, in key order; at least one
 */
record OperatorStageIR(KeyHashSchema.Kind kind, List<KeyType> keys) implements OperatorIR {

  OperatorStageIR {
    keys = List.copyOf(keys);
    if (keys.isEmpty()) {
      throw new IllegalArgumentException("an operator stage needs a key");
    }
    if (kind != KeyHashSchema.Kind.GROUP_KEYS) {
      for (KeyType key : keys) {
        if (key != KeyType.INTERNAL_ID) {
          throw new IllegalArgumentException("a hash-join key is an internal ID, not " + key);
        }
      }
    }
    if (kind == KeyHashSchema.Kind.JOIN_PROBE && keys.size() != 1) {
      throw new IllegalArgumentException("a probe stage hashes one unflat key");
    }
  }

  /** The canonical text the stage cache key starts with; it names every key type in order. */
  @Override
  public String canonical() {
    StringBuilder text = new StringBuilder("operator ").append(kind).append(" keys=");
    for (int k = 0; k < keys.size(); k++) {
      text.append(k == 0 ? "" : ",").append(keys.get(k));
    }
    return text.append('\n').toString();
  }
}
