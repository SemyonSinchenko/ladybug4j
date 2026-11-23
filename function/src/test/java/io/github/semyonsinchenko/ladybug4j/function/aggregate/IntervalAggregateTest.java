package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyHashing;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code MIN} and {@code MAX} over {@code INTERVAL} (change 144) on each update path, with the
 * canonical spelling as their state, and the steady-state allocation of the interval key paths.
 */
@Timeout(120)
class IntervalAggregateTest {

  private static final int ROWS = 64;
  private static final long DAY = 86_400_000_000L;

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());

  private static int[] identity(int count) {
    int[] positions = new int[count];
    for (int i = 0; i < count; i++) {
      positions[i] = i;
    }
    return positions;
  }

  /** Spellings of 30 days, one day and 31 days, with a null every seventh row when asked. */
  private static void fill(ValueVector vector, boolean nulls) {
    for (int row = 0; row < ROWS; row++) {
      if (nulls && row % 7 == 3) {
        vector.setNull(row);
        continue;
      }
      switch (row % 5) {
        case 0 -> vector.setInt128(row, IntervalMath.word0(0, 30), 0);
        case 1 -> vector.setInt128(row, IntervalMath.word0(1, 0), 0);
        case 2 -> vector.setInt128(row, 0, 30 * DAY);
        case 3 -> vector.setInt128(row, IntervalMath.word0(0, 1), 0);
        default -> vector.setInt128(row, IntervalMath.word0(1, 1), 0);
      }
    }
    vector.setBaseAndCount(0, ROWS);
  }

  private static AggregateEntries entries(AggregateFunction function, MemorySegment region) {
    AggregateEntries entries = new AggregateEntries(ROWS);
    for (int i = 0; i < ROWS; i++) {
      entries.set(i, region, 0, 1, 0, null);
    }
    return entries;
  }

  @Test
  void everyUpdatePathKeepsTheCanonicalExtreme() {
    try (MemoryScope scope = MemoryScope.create("interval-aggregate", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(ROWS, governor, scope);
      try (ValueVector values =
              ValueVector.allocate(
                  VectorLayout.fixedWidth(16, true), ROWS, state, governor, scope);
          ValueVector out =
              ValueVector.allocate(
                  VectorLayout.fixedWidth(16, true), ROWS, state, governor, scope)) {
        out.setBaseAndCount(0, ROWS);
        for (boolean nulls : new boolean[] {false, true}) {
          fill(values, nulls);
          for (AggregateKind kind : List.of(AggregateKind.MIN, AggregateKind.MAX)) {
            long expectedWord0 =
                kind == AggregateKind.MIN ? IntervalMath.word0(0, 1) : IntervalMath.word0(1, 1);
            AggregateFunction function = new AggregateFunction(kind, PhysicalTypeId.INTERVAL, 0);
            MemorySegment each = MemorySegment.ofArray(new byte[function.stateBytes()]);
            function.updateEach(entries(function, each), ROWS, values.view(), identity(ROWS), 1);
            MemorySegment all = MemorySegment.ofArray(new byte[function.stateBytes()]);
            AggregateEntries allEntries = entries(function, all);
            function.updateAll(
                allEntries, 0, values, SelectionVector.all(0, ROWS), identity(ROWS), ROWS, 1);
            AggregateEntries eachEntries = entries(function, each);
            for (AggregateEntries result : List.of(eachEntries, allEntries)) {
              function.write(result, 0, out.openWriteView(0, ROWS), 0, null);
              assertEquals(expectedWord0, out.view().int128Low(0), kind + " nulls " + nulls);
              assertEquals(0, out.view().int128High(0), kind + " nulls " + nulls);
            }
            MemorySegment merged = MemorySegment.ofArray(new byte[function.stateBytes()]);
            AggregateEntries target = entries(function, merged);
            function.combine(target, 0, eachEntries, 0);
            function.combine(target, 0, allEntries, 0);
            function.write(target, 0, out.openWriteView(0, ROWS), 0, null);
            assertEquals(expectedWord0, out.view().int128Low(0), "merged " + kind);
          }
        }
      }
      state.close();
    }
  }

  @Test
  void sumAndAvgStayRejected() {
    for (AggregateKind kind : List.of(AggregateKind.SUM, AggregateKind.AVG)) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new AggregateFunction(kind, PhysicalTypeId.INTERVAL, 0));
    }
  }

  @Tag("allocation")
  @Test
  void intervalKeyPathsAllocateNothingPerBatch() {
    LogicalType interval = LogicalType.of(LogicalTypeId.INTERVAL);
    KeyShape listShape = KeyShape.of(LogicalType.list(interval));
    try (MemoryScope scope = MemoryScope.create("interval-allocation", ScopeRole.WORKER);
        Arena arena = Arena.ofConfined();
        NestedValues nested = new NestedValues(listShape, governor)) {
      DataChunkState state = DataChunkState.create(ROWS, governor, scope);
      List<Object> lists = new ArrayList<>();
      for (int row = 0; row < ROWS; row++) {
        lists.add(
            List.of(
                new io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128(
                    IntervalMath.word0(0, 30 + row), DAY)));
      }
      try (ValueVector values =
              ValueVector.allocate(
                  VectorLayout.fixedWidth(16, true), ROWS, state, governor, scope);
          ValueVector hashes =
              ValueVector.allocate(
                  VectorLayout.fixedWidth(8, false), ROWS, state, governor, scope);
          ValueVector store =
              NestedTestValues.vector(LogicalType.list(interval), lists, state, governor, scope)) {
        fill(values, true);
        hashes.setBaseAndCount(0, ROWS);
        store.setBaseAndCount(0, ROWS);
        int[] positions = identity(ROWS);
        long[] hashOut = new long[ROWS];
        MemorySegment records = arena.allocate(17L * ROWS);
        SelectionVector all = SelectionVector.all(0, ROWS);
        var valueView = values.view();
        var hashView = hashes.openWriteView(0, ROWS);
        AllocationBudget.assertAtMost(
            "interval hash",
            0,
            () -> {
              KeyHashing.hashInto(KeyType.INTERVAL, valueView, positions, ROWS, hashOut);
              VectorHashFunctions.computeHash(KeyType.INTERVAL, values, all, hashView);
            });
        AllocationBudget.assertAtMost(
            "interval order keys",
            0,
            () ->
                FixedWidthValues.encodeIntervalOrderKeys(
                    valueView, positions, ROWS, records, 0, 17, true));
        AllocationBudget.assertAtMost(
            "nested canonical rewrite", 0, () -> nested.canonicalizeIntervalLeaves(store, 0, ROWS));
        AggregateFunction function =
            new AggregateFunction(AggregateKind.MIN, PhysicalTypeId.INTERVAL, 0);
        MemorySegment region = arena.allocate((long) ROWS * function.stateBytes());
        AggregateEntries entries = new AggregateEntries(ROWS);
        for (int i = 0; i < ROWS; i++) {
          entries.set(i, region, 0, ROWS, i, null);
        }
        AllocationBudget.assertAtMost(
            "interval MIN update",
            0,
            () -> function.updateEach(entries, ROWS, valueView, positions, 1));
      }
      state.close();
    }
  }
}
