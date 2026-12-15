package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.util.Arrays;
import java.util.Comparator;
import java.util.Random;
import org.junit.jupiter.api.Test;

class BoundOffsetOrderTest {

  @Test
  void sortsByOffsetAndKeepsDuplicatesInSelectionOrder() {
    long[] offsets = {7, 3, 7, 0, 3, 9, 7};
    int[] positions = {0, 1, 2, 3, 4, 5, 6};
    new BoundOffsetOrder().sort(offsets, positions, offsets.length);
    assertArrayEquals(new long[] {0, 3, 3, 7, 7, 7, 9}, offsets);
    assertArrayEquals(new int[] {3, 1, 4, 0, 2, 6, 5}, positions);
  }

  @Test
  void leavesAnOrderedBatchAndTheTailBeyondCountUntouched() {
    long[] offsets = {1, 2, 2, 5, 0};
    int[] positions = {9, 4, 8, 1, 7};
    new BoundOffsetOrder().sort(offsets, positions, 4);
    assertArrayEquals(new long[] {1, 2, 2, 5, 0}, offsets);
    assertArrayEquals(new int[] {9, 4, 8, 1, 7}, positions);
  }

  @Test
  void matchesAStableReferenceSortOnRandomBatches() {
    Random random = new Random(20261214L);
    BoundOffsetOrder order = new BoundOffsetOrder();
    for (int round = 0; round < 200; round++) {
      int count = 1 + random.nextInt(5000);
      long bound = round % 3 == 0 ? 16 : 1L << 40;
      long[] offsets = new long[count];
      int[] positions = new int[count];
      for (int i = 0; i < count; i++) {
        offsets[i] = Math.floorMod(random.nextLong(), bound);
        positions[i] = random.nextInt(1 << 20);
      }
      assertSortedLikeReference(order, offsets, positions);
    }
  }

  @Test
  void offsetsTooWideForPackingTakeTheMergeSort() {
    Random random = new Random(7L);
    BoundOffsetOrder order = new BoundOffsetOrder();
    for (int count : new int[] {2, 3, 64, 2048, 3001}) {
      long[] offsets = new long[count];
      int[] positions = new int[count];
      for (int i = 0; i < count; i++) {
        offsets[i] = Long.MAX_VALUE - random.nextInt(count / 2 + 1);
        positions[i] = i;
      }
      assertSortedLikeReference(order, offsets, positions);
    }
  }

  private static void assertSortedLikeReference(
      BoundOffsetOrder order, long[] offsets, int[] positions) {
    int count = offsets.length;
    Integer[] permutation = new Integer[count];
    Arrays.setAll(permutation, i -> i);
    Arrays.sort(permutation, Comparator.comparingLong(i -> offsets[i]));
    long[] expectedOffsets = new long[count];
    int[] expectedPositions = new int[count];
    for (int i = 0; i < count; i++) {
      expectedOffsets[i] = offsets[permutation[i]];
      expectedPositions[i] = positions[permutation[i]];
    }
    order.sort(offsets, positions, count);
    assertArrayEquals(expectedOffsets, offsets);
    assertArrayEquals(expectedPositions, positions);
  }
}
