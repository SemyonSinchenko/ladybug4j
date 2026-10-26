package io.github.semyonsinchenko.ladybug4j.common.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AllocationBudgetTest {

  // Escaping sink so the JIT cannot scalar-replace the allocating loop's arrays.
  static volatile Object sink;

  private final long[] values = new long[2048];
  private long total;

  @Test
  void primitiveLoopAllocatesNothing() {
    for (int i = 0; i < values.length; i++) {
      values[i] = i;
    }
    long measured =
        AllocationBudget.assertAtMost(
            "primitive sum",
            0,
            () -> {
              long sum = 0;
              for (int i = 0; i < values.length; i++) {
                sum += values[i];
              }
              total += sum;
            });
    assertEquals(0, measured);
  }

  @Test
  void allocatingLoopFailsTheBudget() {
    AssertionError failure =
        assertThrows(
            AssertionError.class,
            () -> AllocationBudget.assertAtMost("array per call", 0, () -> sink = new long[16]));
    assertTrue(failure.getMessage().contains("array per call"), failure.getMessage());
  }

  @Test
  void measurementTracksBytesPerCall() {
    long measured = AllocationBudget.bytesPerIteration(() -> sink = new long[16]);
    // 16 longs plus an array header: at least the payload, well under a kilobyte.
    assertTrue(measured >= 128 && measured < 1024, "measured " + measured);
  }

  @Test
  void rowCountDependenceIsReported() {
    AllocationBudget.assertRowCountIndependent("shells", 96, 104, 16);
    assertThrows(
        AssertionError.class,
        () -> AllocationBudget.assertRowCountIndependent("per row", 96, 96 + 2048 * 16, 16));
  }
}
