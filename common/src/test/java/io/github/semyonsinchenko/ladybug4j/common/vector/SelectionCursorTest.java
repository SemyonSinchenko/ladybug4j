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
        }
      }
      // ALL forms, including windows that start inside the domain, as slices produce.
      for (int[] window : new int[][] {{0, 0}, {0, domain}, {7, 100}, {63, 65}, {999, 1}}) {
        SelectionVector all = SelectionVector.all(window[0], window[1]);
        int[] expected = IntStream.range(window[0], window[0] + window[1]).toArray();
        assertArrayEquals(expected, iterate(cursor, all));
        assertArrayEquals(viaNextPosition(all), iterate(cursor, all));
      }
    }
  }

  @Test
  @Timeout(60)
  void indexedIterationIsLinear() {
    try (MemoryScope scope = MemoryScope.create("linear", ScopeRole.WORKER)) {
      long small = bestIterationNanos(250_000, scope);
      long large = bestIterationNanos(2_000_000, scope);
      // Eight times the positions: linear work is about 8x, n log n with a search per step more.
      assertTrue(
          large < Math.max(small, 1_000_000L) * 24,
          "2,000,000 positions took " + large + " ns, 250,000 took " + small + " ns");
    }
  }

  private long bestIterationNanos(int count, MemoryScope scope) {
    int[] positions = IntStream.range(0, count).map(i -> i * 2).toArray();
    try (SelectionVector selection =
        SelectionVector.indexed(positions, count * 2, governor, scope)) {
      SelectionCursor cursor = new SelectionCursor();
      long best = Long.MAX_VALUE;
      long checksum = 0;
      for (int round = 0; round < 5; round++) {
        long start = System.nanoTime();
        cursor.reset(selection);
        for (int row = cursor.next(); row >= 0; row = cursor.next()) {
          checksum += row;
        }
        best = Math.min(best, System.nanoTime() - start);
      }
      assertEquals(5L * count * (count - 1L), checksum);
      return best;
    }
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
