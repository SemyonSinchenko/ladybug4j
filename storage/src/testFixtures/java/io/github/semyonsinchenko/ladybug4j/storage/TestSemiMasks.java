package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;

/**
 * Semi masks for tests that build masks by hand. A mask's words are governed off-heap scratch
 * (change 130), so these come from one unbounded test governor in one test scope that lives as long
 * as the test JVM. A test that checks budgets or leaks creates its masks from its own governor and
 * scope instead.
 */
public final class TestSemiMasks {

  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 40, new MemoryMetrics());
  private static final MemoryScope SCOPE = MemoryScope.create("test-semi-masks", ScopeRole.QUERY);

  private TestSemiMasks() {}

  /** A mask over {@code [0, maxOffset]}. */
  public static SemiMask create(long maxOffset) {
    return SemiMask.create(maxOffset, GOVERNOR, SCOPE);
  }
}
