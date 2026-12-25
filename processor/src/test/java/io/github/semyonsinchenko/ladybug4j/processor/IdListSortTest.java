package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.sort.IdListSort;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Intersect "Intersect maps to sorted builds and an intersecting probe": an intersect build's list
 * positions come out in native {@code internalID_t} order, table ID first, for sorted, reversed,
 * duplicated, mixed-table, and random lists, including the insertion-sort cutoff.
 */
class IdListSortTest {

  @Test
  void positionsFollowTableThenOffsetOrder() {
    MemoryGovernor governor = new MemoryGovernor(1L << 24, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("id list sort", ScopeRole.QUERY);
        DataChunk chunk = DataChunk.create(2048, governor, scope)) {
      ValueVector ids =
          ValueVector.allocate(
              VectorLayout.internalId(false), 2048, chunk.state(), governor, scope);
      chunk.setVector(0, ids);
      Random random = new Random(141);
      for (int count : new int[] {0, 1, 2, 15, 16, 17, 100, 2048}) {
        for (int shape = 0; shape < 6; shape++) {
          long[] tables = new long[count];
          long[] offsets = new long[count];
          for (int i = 0; i < count; i++) {
            switch (shape) {
              case 0 -> offsets[i] = i;
              case 1 -> offsets[i] = count - i;
              case 2 -> offsets[i] = i / 3;
              case 3 -> {
                tables[i] = random.nextInt(3);
                offsets[i] = random.nextInt(50);
              }
              case 4 -> {
                // One table, shuffled offsets: the packed-key sort.
                tables[i] = 7;
                offsets[i] = random.nextInt(1 << 20);
              }
              default -> offsets[i] = random.nextLong() >>> 1;
            }
          }
          chunk.reset(count);
          VectorView view = ids.view();
          for (int i = 0; i < count; i++) {
            view.setId(i, tables[i], offsets[i]);
          }
          int[] positions = new int[count];
          for (int i = 0; i < count; i++) {
            positions[i] = i;
          }
          IdListSort.sort(positions, count, ids.view(), new long[count], new long[count]);
          long[][] expected = new long[count][];
          long[][] actual = new long[count][];
          for (int i = 0; i < count; i++) {
            expected[i] = new long[] {tables[i], offsets[i]};
            actual[i] = new long[] {tables[positions[i]], offsets[positions[i]]};
          }
          Arrays.sort(
              expected,
              (left, right) ->
                  left[0] != right[0]
                      ? Long.compare(left[0], right[0])
                      : Long.compare(left[1], right[1]));
          assertArrayEquals(expected, actual, "count " + count + " shape " + shape);
          int[] sortedPositions = positions.clone();
          Arrays.sort(sortedPositions);
          for (int i = 0; i < count; i++) {
            assertEquals(i, sortedPositions[i], "a permutation");
          }
        }
      }
    } finally {
      governor.close();
    }
  }
}
