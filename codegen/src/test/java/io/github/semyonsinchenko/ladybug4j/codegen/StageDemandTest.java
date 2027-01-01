package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.function.IntToLongFunction;
import org.junit.jupiter.api.Test;

/**
 * The warm rule of a stage key's class, driven directly with made-up quanta on a test clock: 64
 * evaluations per quantum, 2 ms of wall time between quanta.
 */
class StageDemandTest {

  private static final int RUNS = 64;
  private static final long QUANTUM_GAP = 2_000_000L;

  /** The quanta until the class is warm, or -1 after {@code limit}. */
  private static int quantaUntilWarm(
      StageDemand.Record record, IntToLongFunction rows, IntToLongFunction nanosPerRow, int limit) {
    for (int q = 0; q < limit; q++) {
      long r = rows.applyAsLong(q);
      if (record.recordWarmUp(
          RUNS, r, RUNS * r * nanosPerRow.applyAsLong(q), false, q * QUANTUM_GAP)) {
        return q + 1;
      }
    }
    return -1;
  }

  @Test
  void fullBatchesBecomeWarmAfterTheCompileMargin() {
    int quanta = quantaUntilWarm(new StageDemand.Record(), q -> 2_048, q -> 1, 1_000);
    // C2's thresholds pass at the 10th quantum (640 runs); 150 ms later is 75 quanta on.
    assertEquals(10 + 75, quanta);
  }

  @Test
  void smallBatchesAfterAFullOneBecomeWarm() {
    // 200 ns per call plus 1 ns per row: the first full batch has the lowest time per row.
    int quanta =
        quantaUntilWarm(
            new StageDemand.Record(), q -> q == 0 ? 2_048 : 16, q -> q == 0 ? 1 : 13, 1_000);
    assertTrue(quanta > 0 && quanta <= 10 + 75 + 1, "" + quanta);
  }

  @Test
  void aTimeThatNeverSettlesBecomesWarmWithinTheBound() {
    int result =
        quantaUntilWarm(new StageDemand.Record(), q -> 2_048, q -> 1L << Math.min(q, 40), 1_000);
    assertTrue(result > 0, "warm within the bound");
    assertTrue(result <= 10 + 75 + StageDemand.WARM_SETTLE_QUANTA, "" + result);
  }

  @Test
  void aFailedQuantumIsNoSample() {
    StageDemand.Record clean = new StageDemand.Record();
    int expected = quantaUntilWarm(clean, q -> 2_048, q -> 10, 1_000);
    StageDemand.Record failed = new StageDemand.Record();
    // A failure on the first row: almost no time for a full batch's worth of rows.
    assertFalse(failed.recordWarmUp(1, 2_048, 5, true, 0));
    assertEquals(expected, quantaUntilWarm(failed, q -> 2_048, q -> 10, 1_000));
    assertTrue(failed.warmNanos() > clean.warmNanos(), "its time still counts against the share");
  }

  @Test
  void oneRowBatchesWaitForTheInvocationThreshold() {
    StageDemand.Record record = new StageDemand.Record();
    int quanta = quantaUntilWarm(record, q -> 1, q -> 50, 1_000);
    // 600 runs of one row are far below C2's work threshold; only 5,000 runs queue C2.
    int threshold = (int) (StageDemand.C2_INVOCATIONS / RUNS) + 1;
    assertEquals(threshold + 75, quanta);
  }

  @Test
  void aQueuedClassWaitsForTheCompileWithoutFurtherQuanta() {
    StageDemand.Record record = new StageDemand.Record();
    int q = 0;
    while (!record.waitsForCompile(q * QUANTUM_GAP)) {
      assertFalse(record.recordWarmUp(RUNS, 2_048, RUNS * 2_048L, false, q * QUANTUM_GAP));
      q++;
    }
    // C2's thresholds pass at the 10th quantum; the 1,500 warm-up runs hold after the 24th.
    assertEquals(24, q);
    long thresholdAt = 9 * QUANTUM_GAP;
    assertTrue(record.waitsForCompile(thresholdAt + StageDemand.WARM_COMPILE_NANOS - 1));
    long after = thresholdAt + StageDemand.WARM_COMPILE_NANOS;
    assertFalse(record.waitsForCompile(after));
    // One quantum once the margin passed, whose time per row settled, makes the class warm.
    assertTrue(record.recordWarmUp(RUNS, 2_048, RUNS * 2_048L, false, after));
    assertFalse(record.waitsForCompile(after));
  }
}
