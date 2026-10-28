package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;

/**
 * The named pools of a {@link MemoryManager} budget. Every reservation names one pool; current and
 * high-water bytes are accounted per pool.
 *
 * <p>Evictable pools ({@link #PAGE_CACHE}, {@link #DERIVED}) are capped at their share and never
 * wait. {@link #EXECUTION} and {@link #CLIENT_RESULTS} are bounded only by the budget: they may
 * evict the evictable pools and then wait.
 *
 * <p>Codes are explicit values, never ordinals, so declaration order can never change identity.
 */
public enum MemoryPool implements StableCode {
  PAGE_CACHE(1),
  EXECUTION(2),
  CLIENT_RESULTS(3),
  DERIVED(4);

  private final int stableCode;

  MemoryPool(int stableCode) {
    this.stableCode = stableCode;
  }

  /** Whether reservations in this pool are capped at its share and released by eviction. */
  public boolean evictable() {
    return switch (this) {
      case PAGE_CACHE, DERIVED -> true;
      case EXECUTION, CLIENT_RESULTS -> false;
    };
  }

  /** The pool's default share of the budget, in percent; from {@link Limits}. */
  public int sharePercent() {
    return switch (this) {
      case PAGE_CACHE -> Limits.PAGE_CACHE_SHARE_PERCENT;
      case EXECUTION -> Limits.EXECUTION_SHARE_PERCENT;
      case CLIENT_RESULTS -> Limits.CLIENT_RESULTS_SHARE_PERCENT;
      case DERIVED -> Limits.DERIVED_SHARE_PERCENT;
    };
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
