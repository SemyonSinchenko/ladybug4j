package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * The stable lifetime role of a {@link MemoryScope}, mirroring the ownership duties of query,
 * worker, pool, sink, page-pin, and client-result state.
 *
 * <p>Codes are explicit values, never ordinals. A {@code RESULT} scope is the only scope whose
 * retained buffers legitimately outlive the query that produced them.
 */
public enum ScopeRole implements StableCode {
  QUERY(1),
  WORKER(2),
  POOL(3),
  SINK(4),
  PAGE_PIN(5),
  RESULT(6);

  private final int stableCode;

  ScopeRole(int stableCode) {
    this.stableCode = stableCode;
  }

  @Override
  public int stableCode() {
    return stableCode;
  }

  @Override
  public String stableName() {
    return name();
  }
}
