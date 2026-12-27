package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The temporal adjacency structure: content and order per bound node (nulls last, ties in native
 * order), the per-node range search with inclusive and exclusive bounds on either side, bound
 * normalization, widened {@code INT32} and {@code DATE} values, and the in-place sort.
 */
class TemporalAdjacencyTest {

  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 30, new MemoryMetrics());

  /** One node table {@code N} of {@code nodes} rows and a forward table {@code E(v type)}. */
  private static InMemoryTables.Builder table(int nodes, LogicalTypeId type) {
    Object[] ids = new Object[nodes];
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
    }
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "E",
                "N",
                "N",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("v", type));
    return InMemoryTables.builder(schema).column("N", "id", ids);
  }

  private static TemporalAdjacency build(RelTableSource source, RelDirection direction) {
    return TemporalAdjacencyBuilder.build(
        new TemporalAdjacencyKey(source.relTableId(), direction, 2),
        source,
        InMemoryReads.snapshot(),
        GOVERNOR,
        InMemoryReads.SCOPE,
        () -> {});
  }

  private static long[] positions(
      TemporalAdjacency adjacency, long node, TemporalAdjacencyBounds b) {
    long[] out = new long[64];
    int count = adjacency.rangePositions(node, b, out);
    return Arrays.copyOf(out, count);
  }

  @Test
  void tiesAndNullsSortByValueThenNativeOrderWithNullsLast() {
    // Native adjacency order of node 0: 5, null, 3, 5 (CSR rows 0..3).
    InMemoryTables tables =
        table(2, LogicalTypeId.INT64)
            .edge("E", 0, 1, 5L)
            .edge("E", 0, 1, (Object) null)
            .edge("E", 0, 0, 3L)
            .edge("E", 0, 1, 5L)
            .build();
    TemporalAdjacency adjacency = build(tables.relTable("E"), RelDirection.FWD);
    try {
      assertEquals(2, adjacency.boundNodeCount());
      assertEquals(4, adjacency.entryCount());
      assertEquals(0, adjacency.entryStart(0));
      assertEquals(4, adjacency.entryEnd(0));
      assertEquals(adjacency.entryEnd(0), adjacency.entryStart(1));
      assertEquals(adjacency.entryStart(1), adjacency.entryEnd(1));
      assertEquals(3, adjacency.value(0));
      assertEquals(2, adjacency.position(0));
      assertEquals(5, adjacency.value(1));
      assertEquals(0, adjacency.position(1));
      assertEquals(5, adjacency.value(2));
      assertEquals(3, adjacency.position(2));
      assertTrue(adjacency.isNull(3));
      assertEquals(1, adjacency.position(3));
      for (int entry = 0; entry < 3; entry++) {
        assertFalse(adjacency.isNull(entry));
      }
    } finally {
      adjacency.residency().tryRelease();
    }
  }

  @Test
  void rangeSearchReturnsAscendingNativePositionsForEveryBoundShape() {
    // Node 0, rows 0..6: 40, 10, 30, 20, null, 30, 10.
    InMemoryTables.Builder builder = table(3, LogicalTypeId.INT64);
    for (Long value : new Long[] {40L, 10L, 30L, 20L, null, 30L, 10L}) {
      builder.edge("E", 0, 1, value);
    }
    builder.edge("E", 2, 1, 7L);
    TemporalAdjacency adjacency = build(builder.build().relTable("E"), RelDirection.FWD);
    try {
      TemporalAdjacencyBounds all = TemporalAdjacencyBounds.ALL;
      assertArrayEquals(new long[] {0, 1, 2, 3, 5, 6}, positions(adjacency, 0, all));
      // Below, above, and the empty node.
      assertArrayEquals(new long[0], positions(adjacency, 0, bounds(true, 0, true, true, 9, true)));
      assertArrayEquals(
          new long[0], positions(adjacency, 0, bounds(true, 41, true, false, 0, true)));
      assertArrayEquals(new long[0], positions(adjacency, 1, all));
      // Inside, inclusive and exclusive on each side.
      assertArrayEquals(
          new long[] {2, 3, 5}, positions(adjacency, 0, bounds(true, 20, true, true, 30, true)));
      assertArrayEquals(
          new long[] {2, 5}, positions(adjacency, 0, bounds(true, 20, false, true, 30, true)));
      assertArrayEquals(
          new long[] {3}, positions(adjacency, 0, bounds(true, 20, true, true, 30, false)));
      assertArrayEquals(
          new long[0], positions(adjacency, 0, bounds(true, 20, false, true, 30, false)));
      // One side only, and across the whole range.
      assertArrayEquals(
          new long[] {0, 2, 5}, positions(adjacency, 0, bounds(true, 30, true, false, 0, false)));
      assertArrayEquals(
          new long[] {1, 6}, positions(adjacency, 0, bounds(false, 0, false, true, 20, false)));
      assertArrayEquals(
          new long[] {0, 1, 2, 3, 5, 6},
          positions(adjacency, 0, bounds(true, -5, true, true, Long.MAX_VALUE, true)));
      assertArrayEquals(
          new long[] {7}, positions(adjacency, 2, bounds(true, 7, true, true, 7, true)));
      assertArrayEquals(new long[0], positions(adjacency, 0, TemporalAdjacencyBounds.EMPTY));
      assertThrows(
          IndexOutOfBoundsException.class, () -> adjacency.rangePositions(0, all, new long[2]));
    } finally {
      adjacency.residency().tryRelease();
    }
  }

  @Test
  void parallelEdgesWithEqualValuesAreReturnedOnceEachInNativeOrder() {
    InMemoryTables tables =
        table(2, LogicalTypeId.INT64)
            .edge("E", 0, 1, 9L)
            .edge("E", 0, 0, 3L)
            .edge("E", 0, 1, 9L)
            .build();
    TemporalAdjacency adjacency = build(tables.relTable("E"), RelDirection.FWD);
    try {
      assertArrayEquals(
          new long[] {0, 2}, positions(adjacency, 0, bounds(true, 9, true, true, 9, true)));
    } finally {
      adjacency.residency().tryRelease();
    }
  }

  @Test
  void int32AndDateValuesAreWidened() {
    InMemoryTables ints =
        table(1, LogicalTypeId.INT32)
            .edge("E", 0, 0, Integer.MAX_VALUE)
            .edge("E", 0, 0, Integer.MIN_VALUE)
            .edge("E", 0, 0, -1)
            .build();
    TemporalAdjacency adjacency = build(ints.relTable("E"), RelDirection.FWD);
    try {
      assertEquals(Integer.MIN_VALUE, adjacency.value(0));
      assertEquals(-1, adjacency.value(1));
      assertEquals(Integer.MAX_VALUE, adjacency.value(2));
      assertArrayEquals(
          new long[] {0, 2}, positions(adjacency, 0, bounds(true, -1, true, true, 1L << 40, true)));
    } finally {
      adjacency.residency().tryRelease();
    }
    InMemoryTables dates =
        table(1, LogicalTypeId.DATE)
            .edge("E", 0, 0, LocalDate.of(2024, 3, 1))
            .edge("E", 0, 0, LocalDate.of(1969, 12, 31))
            .build();
    TemporalAdjacency byDate = build(dates.relTable("E"), RelDirection.FWD);
    try {
      assertEquals(-1, byDate.value(0));
      assertEquals(LocalDate.of(2024, 3, 1).toEpochDay(), byDate.value(1));
    } finally {
      byDate.residency().tryRelease();
    }
  }

  @Test
  void boundsNormalizeToInclusiveValues() {
    assertEquals(new TemporalAdjacencyBounds(11, 19), bounds(true, 10, false, true, 20, false));
    assertEquals(TemporalAdjacencyBounds.ALL, bounds(false, 3, false, false, 4, false));
    assertSame(TemporalAdjacencyBounds.EMPTY, bounds(true, Long.MAX_VALUE, false, false, 0, false));
    assertSame(TemporalAdjacencyBounds.EMPTY, bounds(false, 0, false, true, Long.MIN_VALUE, false));
    assertSame(TemporalAdjacencyBounds.EMPTY, bounds(true, 5, true, true, 4, true));
    assertTrue(TemporalAdjacencyBounds.EMPTY.isEmpty());
    assertFalse(bounds(true, 5, true, true, 5, true).isEmpty());
  }

  @Test
  void boundsIntersectToTheTightestWindow() {
    TemporalAdjacencyBounds lower = bounds(true, 10, true, false, 0, false);
    TemporalAdjacencyBounds upper = bounds(false, 0, false, true, 20, false);
    assertEquals(new TemporalAdjacencyBounds(10, 19), lower.intersect(upper));
    assertEquals(
        new TemporalAdjacencyBounds(12, 19),
        lower.intersect(upper).intersect(bounds(true, 11, false, false, 0, false)));
    assertSame(
        TemporalAdjacencyBounds.EMPTY, lower.intersect(bounds(false, 0, false, true, 10, false)));
    assertEquals(lower, lower.intersect(TemporalAdjacencyBounds.ALL));
    assertSame(TemporalAdjacencyBounds.EMPTY, lower.intersect(TemporalAdjacencyBounds.EMPTY));
  }

  @Test
  void unsupportedTypesHaveNoValueWidth() {
    for (LogicalTypeId type : LogicalTypeId.values()) {
      int width = TemporalAdjacencyStore.valueWidth(type);
      boolean expected =
          java.util.EnumSet.of(
                  LogicalTypeId.INT64,
                  LogicalTypeId.INT32,
                  LogicalTypeId.DATE,
                  LogicalTypeId.TIMESTAMP,
                  LogicalTypeId.TIMESTAMP_SEC,
                  LogicalTypeId.TIMESTAMP_MS,
                  LogicalTypeId.TIMESTAMP_NS,
                  LogicalTypeId.TIMESTAMP_TZ)
              .contains(type);
      assertEquals(expected, width != 0, type.name());
    }
  }

  @Test
  void inPlaceSortMatchesAReferenceSortForEveryShape() {
    Random random = new Random(149);
    try (MemoryScope scope = MemoryScope.create("temporal-sort", ScopeRole.WORKER)) {
      for (int shape = 0; shape < 6; shape++) {
        int count = 1 + random.nextInt(5_000);
        long[] values = new long[count];
        long[] positions = new long[count];
        for (int i = 0; i < count; i++) {
          values[i] =
              switch (shape) {
                case 0 -> random.nextInt(20);
                case 1 -> count - i;
                case 2 -> 7;
                case 3 -> i;
                case 4 -> random.nextLong();
                default -> i % 2 == 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
              };
          positions[i] = i * 3L;
        }
        for (int depth : new int[] {64, 0}) {
          long[][] sorted = sortOffHeap(scope, values, positions, depth);
          long[][] expected = referenceSort(values, positions);
          assertArrayEquals(expected[0], sorted[0], "values of shape " + shape);
          assertArrayEquals(expected[1], sorted[1], "positions of shape " + shape);
        }
      }
    }
  }

  @Test
  void positionSortMatchesArraysSortWithoutTheHeapFallbackAndWithIt() {
    Random random = new Random(1490);
    for (int shape = 0; shape < 5; shape++) {
      int count = random.nextInt(20_000);
      long[] input = new long[count];
      for (int i = 0; i < count; i++) {
        input[i] =
            switch (shape) {
              case 0 -> i * 2L;
              case 1 -> (count - i) * 3L;
              case 2 -> i < count / 2 ? i : 10L * count - i;
              default -> random.nextLong() >>> 2;
            };
      }
      long[] expected = input.clone();
      Arrays.sort(expected);
      long[] sorted = input.clone();
      TemporalAdjacency.sortAscending(sorted, 0, count);
      assertArrayEquals(expected, sorted, "shape " + shape);
      long[] heap = input.clone();
      TemporalAdjacency.sortAscending(heap, 0, count, 0);
      assertArrayEquals(expected, heap, "heap sort, shape " + shape);
    }
  }

  private static long[][] sortOffHeap(
      MemoryScope scope, long[] values, long[] positions, int depth) {
    int count = values.length;
    ScratchBuffers.Allocation valueBuffer = ScratchBuffers.allocate(count * 8L, GOVERNOR, scope);
    ScratchBuffers.Allocation positionBuffer = ScratchBuffers.allocate(count * 8L, GOVERNOR, scope);
    try {
      MemorySegment v = valueBuffer.segment();
      MemorySegment p = positionBuffer.segment();
      MemorySegment.copy(values, 0, v, ValueLayout.JAVA_LONG, 0, count);
      MemorySegment.copy(positions, 0, p, ValueLayout.JAVA_LONG, 0, count);
      if (depth == 0) {
        TemporalAdjacencyBuilder.quickSort(v, p, 0, count - 1, 0);
      } else {
        TemporalAdjacencyBuilder.sort(v, p, 0, count - 1);
      }
      long[] outValues = new long[count];
      long[] outPositions = new long[count];
      MemorySegment.copy(v, ValueLayout.JAVA_LONG, 0, outValues, 0, count);
      MemorySegment.copy(p, ValueLayout.JAVA_LONG, 0, outPositions, 0, count);
      return new long[][] {outValues, outPositions};
    } finally {
      valueBuffer.lease().close();
      valueBuffer.owner().close();
      positionBuffer.lease().close();
      positionBuffer.owner().close();
    }
  }

  private static long[][] referenceSort(long[] values, long[] positions) {
    List<long[]> pairs = new ArrayList<>();
    for (int i = 0; i < values.length; i++) {
      pairs.add(new long[] {values[i], positions[i]});
    }
    pairs.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
    long[] outValues = new long[values.length];
    long[] outPositions = new long[values.length];
    for (int i = 0; i < values.length; i++) {
      outValues[i] = pairs.get(i)[0];
      outPositions[i] = pairs.get(i)[1];
    }
    return new long[][] {outValues, outPositions};
  }

  static TemporalAdjacencyBounds bounds(
      boolean hasLower,
      long lower,
      boolean lowerInclusive,
      boolean hasUpper,
      long upper,
      boolean upperInclusive) {
    return TemporalAdjacencyBounds.of(
        hasLower, lower, lowerInclusive, hasUpper, upper, upperInclusive);
  }
}
