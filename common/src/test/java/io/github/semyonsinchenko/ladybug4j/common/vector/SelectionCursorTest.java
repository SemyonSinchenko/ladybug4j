package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Constant-time cursor iteration agrees with random-access iteration for every form. */
class SelectionCursorTest {

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  @Test
  void cursorMatchesNextPositionOverEveryFormAndShape() {
    int domain = 1000;
    Random random = new Random(6);
    List<int[]> shapes = new ArrayList<>();
    shapes.add(new int[0]);
    shapes.add(IntStream.range(0, domain).toArray());
    shapes.add(IntStream.range(0, domain).filter(i -> random.nextInt(50) == 0).toArray());
    shapes.add(new int[] {0, 63, 64, 127, 128, domain - 1});
    shapes.add(IntStream.range(domain - 37, domain).toArray());
    try (MemoryScope scope = MemoryScope.create("cursor", ScopeRole.WORKER)) {
      SelectionCursor cursor = new SelectionCursor();
      for (int[] positions : shapes) {
        try (SelectionVector indexed = SelectionVector.indexed(positions, domain, governor, scope);
            SelectionVector bitmask =
                SelectionVector.bitmask(
                    words(positions, domain), positions.length, domain, governor, scope)) {
          assertArrayEquals(positions, iterate(cursor, indexed));
          assertArrayEquals(positions, iterate(cursor, bitmask));
          assertArrayEquals(viaNextPosition(indexed), iterate(cursor, indexed));
          assertArrayEquals(viaNextPosition(bitmask), iterate(cursor, bitmask));
          assertArrayEquals(positions, filled(indexed));
          assertArrayEquals(positions, filled(bitmask));
        }
      }
      // ALL forms, including windows that start inside the domain, as slices produce.
      for (int[] window : new int[][] {{0, 0}, {0, domain}, {7, 100}, {63, 65}, {999, 1}}) {
        SelectionVector all = SelectionVector.all(window[0], window[1]);
        int[] expected = IntStream.range(window[0], window[0] + window[1]).toArray();
        assertArrayEquals(expected, iterate(cursor, all));
        assertArrayEquals(viaNextPosition(all), iterate(cursor, all));
        assertArrayEquals(expected, filled(all));
      }
    }
  }

  /** {@link SelectionCursor#fillPositions} into an array with spare room, trimmed to its count. */
  private static int[] filled(SelectionVector selection) {
    int[] into = new int[(int) selection.selectedCount() + 3];
    java.util.Arrays.fill(into, -7);
    int count = SelectionCursor.fillPositions(selection, into);
    assertEquals(selection.selectedCount(), count);
    assertEquals(-7, into[count], "nothing written past the count");
    return java.util.Arrays.copyOf(into, count);
  }

  /**
   * The cursor reads each stored position once, while {@code nextPosition} binary-searches the
   * whole buffer per step ({@code O(n log n)} with about 20 dependent, cache-unfriendly reads per
   * position at this size). Comparing the two over the same large selection, best of several
   * interleaved rounds after warmup, separates linear from {@code n log n} iteration with a wide
   * margin: a cursor that searched per step would be about as slow as the reference.
   */
  @Test
  @Timeout(120)
  void indexedCursorIsMuchFasterThanSearchingIteration() {
    int count = 1 << 20;
    int[] positions = IntStream.range(0, count).map(i -> i * 3).toArray();
    try (MemoryScope scope = MemoryScope.create("linear", ScopeRole.WORKER);
        SelectionVector selection =
            SelectionVector.indexed(positions, count * 3, governor, scope)) {
      SelectionCursor cursor = new SelectionCursor();
      long expected = 3L * count * (count - 1L) / 2;
      for (int warmup = 0; warmup < 3; warmup++) {
        assertEquals(expected, sumWithCursor(cursor, selection));
        assertEquals(expected, sumWithNextPosition(selection));
      }
      long bestCursor = Long.MAX_VALUE;
      long bestSearch = Long.MAX_VALUE;
      for (int round = 0; round < 7; round++) {
        long start = System.nanoTime();
        assertEquals(expected, sumWithCursor(cursor, selection));
        bestCursor = Math.min(bestCursor, System.nanoTime() - start);
        start = System.nanoTime();
        assertEquals(expected, sumWithNextPosition(selection));
        bestSearch = Math.min(bestSearch, System.nanoTime() - start);
      }
      assertTrue(
          bestCursor * 3 < bestSearch,
          "cursor took " + bestCursor + " ns, searching iteration " + bestSearch + " ns");
    }
  }

  private static long sumWithCursor(SelectionCursor cursor, SelectionVector selection) {
    long sum = 0;
    cursor.reset(selection);
    for (int row = cursor.next(); row >= 0; row = cursor.next()) {
      sum += row;
    }
    return sum;
  }

  private static long sumWithNextPosition(SelectionVector selection) {
    long sum = 0;
    for (int row = selection.nextPosition(0); row >= 0; row = selection.nextPosition(row + 1)) {
      sum += row;
    }
    return sum;
  }

  private static long[] words(int[] positions, int domain) {
    long[] words = new long[(domain + 63) >>> 6];
    for (int position : positions) {
      words[position >>> 6] |= 1L << (position & 63);
    }
    return words;
  }

  private static int[] iterate(SelectionCursor cursor, SelectionVector selection) {
    cursor.reset(selection);
    List<Integer> out = new ArrayList<>();
    for (int row = cursor.next(); row >= 0; row = cursor.next()) {
      out.add(row);
    }
    assertEquals(-1, cursor.next(), "an exhausted cursor stays exhausted");
    return out.stream().mapToInt(Integer::intValue).toArray();
  }

  private static int[] viaNextPosition(SelectionVector selection) {
    List<Integer> out = new ArrayList<>();
    for (int row = selection.nextPosition(0); row >= 0; row = selection.nextPosition(row + 1)) {
      out.add(row);
    }
    return out.stream().mapToInt(Integer::intValue).toArray();
  }
}
