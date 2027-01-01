package io.github.semyonsinchenko.ladybug4j.processor.scan;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The measured order of a scan's predicate stages: it starts in planned order, moves a stage that
 * drops more rows per nanosecond ahead once every stage has enough measured rows, keeps a stage
 * that may raise behind the stages applied before it, ignores gains within its margin, and charges
 * a shared slot's decode to whichever stage reads it first in each order.
 */
class ScanPredicateOrderTest {

  /** One flush of rows given, rows kept, timed evaluation nanoseconds and rows per stage. */
  private static void add(ScanPredicateOrder order, long[] in, long[] kept, long[] nanos) {
    int slots = order.slots();
    order.add(in, kept, nanos, in.clone(), new long[slots], new long[slots]);
  }

  /** Stages in planned order that each read a slot of their own. */
  private static ScanPredicateOrder order(int[] application, boolean[] mayRaise) {
    boolean[][] slots = new boolean[application.length][application.length];
    for (int stage = 0; stage < application.length; stage++) {
      slots[stage][stage] = true;
    }
    return new ScanPredicateOrder(application, mayRaise, slots);
  }

  @Test
  void aCheapSelectiveStageMovesAheadOfAnExpensiveOneThatKeepsMost() {
    ScanPredicateOrder order = order(new int[] {0, 1}, new boolean[2]);
    // Planned: stage 0 keeps 90 % at 10 ns per row, then stage 1 keeps 10 % of what reaches it at
    // 2 ns per row: 10 + 0.9 * 2 = 11.8 ns per row; the other order costs 2 + 0.1 * 10 = 3.
    add(order, new long[] {10_000, 9_000}, new long[] {9_000, 900}, new long[] {100_000, 18_000});
    assertArrayEquals(new int[] {1, 0}, order.order());
    assertEquals(1, order.switches());
  }

  @Test
  void theOrderStaysPlannedUntilEveryStageHasEnoughRows() {
    ScanPredicateOrder order = order(new int[] {0, 1}, new boolean[2]);
    long few = ScanPredicateOrder.MIN_ROWS - 1;
    add(order, new long[] {10_000, few}, new long[] {few, 10}, new long[] {100_000, 2 * few});
    assertArrayEquals(new int[] {0, 1}, order.order());
    add(order, new long[] {1_000, 1_000}, new long[] {900, 10}, new long[] {10_000, 2_000});
    assertArrayEquals(new int[] {1, 0}, order.order());
  }

  @Test
  void aStageThatMayRaiseStaysBehindTheStagesAppliedBeforeIt() {
    // Stage 1 (applied second) may raise; stage 0 guards it, so it never runs first even though it
    // is cheaper and drops more. Stage 2, applied third, is error-free and may move ahead.
    ScanPredicateOrder order = order(new int[] {0, 1, 2}, new boolean[] {false, true, false});
    add(
        order,
        new long[] {10_000, 9_000, 9_000},
        new long[] {9_000, 9_000, 900},
        new long[] {100_000, 9_000, 9_000});
    int[] measured = order.order();
    assertEquals(2, measured[0], "the selective error-free stage runs first");
    for (int position = 0; position < measured.length; position++) {
      if (measured[position] == 1) {
        boolean guardBefore = false;
        for (int earlier = 0; earlier < position; earlier++) {
          guardBefore |= measured[earlier] == 0;
        }
        assertTrue(guardBefore, "stage 1 runs behind stage 0");
      }
    }
  }

  @Test
  void aGainWithinTheMarginKeepsTheOrder() {
    ScanPredicateOrder order = order(new int[] {0, 1}, new boolean[2]);
    int[] planned = order.order();
    // Planned: 10 + 0.5 * 10 = 15 ns per row; reversed: 10 + 0.48 * 10 = 14.8, 1.3 % better.
    add(order, new long[] {10_000, 5_000}, new long[] {5_000, 2_400}, new long[] {100_000, 50_000});
    assertSame(planned, order.order());
    assertEquals(0, order.switches());
  }

  @Test
  void stagesThatDropNothingKeepTheirOrder() {
    ScanPredicateOrder order = order(new int[] {0, 1, 2}, new boolean[3]);
    int[] planned = order.order();
    add(
        order,
        new long[] {10_000, 10_000, 10_000},
        new long[] {10_000, 10_000, 10_000},
        new long[] {50_000, 10_000, 30_000});
    assertSame(planned, order.order());
  }

  @Test
  void anOrderFollowsAChangeOfSelectivity() {
    ScanPredicateOrder order = order(new int[] {0, 1}, new boolean[2]);
    add(order, new long[] {10_000, 9_000}, new long[] {9_000, 900}, new long[] {20_000, 18_000});
    assertArrayEquals(new int[] {1, 0}, order.order());
    // Now stage 1 keeps everything and stage 0 drops most: halved history and fresh counts move
    // stage 0 ahead again.
    for (int flush = 0; flush < 40; flush++) {
      add(
          order,
          new long[] {100_000, 100_000},
          new long[] {5_000, 100_000},
          new long[] {200_000, 200_000});
    }
    assertArrayEquals(new int[] {0, 1}, order.order());
  }

  @Test
  void aSharedSlotsDecodeDoesNotMoveTheOrder() {
    // Both stages read slot 0, which costs 100 ns per row to decode. Planned: 10 + 100, then 0.9 *
    // 30 = 137 ns per row; reversed: 30 + 100, then 0.8 * 10 = 138. Charging the decode to the
    // stage that ran first would rank stage 0 at 1100 and stage 1 at 150 and reverse the order.
    ScanPredicateOrder order =
        new ScanPredicateOrder(new int[] {0, 1}, new boolean[2], new boolean[][] {{true}, {true}});
    int[] planned = order.order();
    order.add(
        new long[] {10_000, 9_000},
        new long[] {9_000, 7_200},
        new long[] {100_000, 270_000},
        new long[] {10_000, 9_000},
        new long[] {1_000_000},
        new long[] {10_000});
    assertSame(planned, order.order());
    assertEquals(0, order.switches());
  }

  @Test
  void anUnreadSlotsDecodeCountsForTheStageThatReadsItFirst() {
    // Stage 0 reads slot 0 (decode 50 ns per row) and keeps 90 %; stage 1 reads slot 1 (decode 2
    // ns)
    // and keeps 10 %; both evaluate in 1 ns. Planned: 51 + 0.9 * 3 = 53.7; reversed: 3 + 0.1 * 51 =
    // 8.1, so the stage over the cheap slot moves ahead.
    ScanPredicateOrder order = order(new int[] {0, 1}, new boolean[2]);
    order.add(
        new long[] {10_000, 9_000},
        new long[] {9_000, 900},
        new long[] {10_000, 9_000},
        new long[] {10_000, 9_000},
        new long[] {500_000, 18_000},
        new long[] {10_000, 9_000});
    assertArrayEquals(new int[] {1, 0}, order.order());
  }
}
