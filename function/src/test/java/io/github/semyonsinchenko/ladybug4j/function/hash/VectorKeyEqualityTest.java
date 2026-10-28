package io.github.semyonsinchenko.ladybug4j.function.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class VectorKeyEqualityTest {

  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final int CAPACITY = 64;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("equality", ScopeRole.WORKER);
    state = DataChunkState.create(CAPACITY, governor, scope);
  }

  @AfterEach
  void tearDown() {
    state.close();
    scope.close();
  }

  /**
   * Left rows hold {@code (a, a, a, null)} and right rows {@code (a, b, null, null)}: equal,
   * unequal, null and value, and two nulls.
   */
  @Test
  void equalityWithNullsFollowsTheSpecTablePerType() {
    List<Supplier<ValueVector[]>> types =
        List.of(
            () ->
                new ValueVector[] {
                  TestVectors.int64(state, governor, scope, 7L, 7L, 7L, null),
                  TestVectors.int64(state, governor, scope, 7L, -7L, null, null)
                },
            () ->
                new ValueVector[] {
                  TestVectors.int32(state, governor, scope, 10957, 10957, 10957, null),
                  TestVectors.int32(state, governor, scope, 10957, 10958, null, null)
                },
            () ->
                new ValueVector[] {
                  TestVectors.bools(state, governor, scope, true, true, true, null),
                  TestVectors.bools(state, governor, scope, true, false, null, null)
                },
            () ->
                new ValueVector[] {
                  TestVectors.strings(state, governor, scope, "ab", "ab", "ab", null),
                  TestVectors.strings(state, governor, scope, "ab", "abc", null, null)
                });
    MemorySegment identity = positions(0, 1, 2, 3);
    for (Supplier<ValueVector[]> type : types) {
      ValueVector[] vectors = type.get();
      try (ValueVector out = output()) {
        VectorView view = out.openWriteView(0, 4);
        VectorKeyEquality.equalsAt(
            VectorHashFunctionsTest.typeOf(vectors[0]),
            vectors[0],
            identity,
            vectors[1],
            identity,
            4,
            false,
            view);
        assertResults(view, true, false, false, false);
        VectorKeyEquality.equalsAt(
            VectorHashFunctionsTest.typeOf(vectors[0]),
            vectors[0],
            identity,
            vectors[1],
            identity,
            4,
            true,
            view);
        assertResults(view, true, false, false, true);
      } finally {
        vectors[0].close();
        vectors[1].close();
      }
    }
  }

  @Test
  void internalIdsCompareTableAndOffsetAtGatheredPositions() {
    ValueVector left =
        TestVectors.ids(state, governor, scope, new long[] {0, 1, 1}, new long[] {5, 5, 6});
    ValueVector right =
        TestVectors.ids(state, governor, scope, new long[] {1, 0, 1}, new long[] {6, 5, 5});
    try (ValueVector out = output()) {
      VectorView view = out.openWriteView(0, 4);
      VectorKeyEquality.equalsAt(
          VectorHashFunctionsTest.typeOf(left),
          left,
          positions(0, 1, 2, 0),
          right,
          positions(1, 2, 0, 0),
          4,
          false,
          view);
      assertResults(view, true, true, true, false);
    } finally {
      left.close();
      right.close();
    }
  }

  @Test
  void positionsOutsideTheRowsAndMismatchedLayoutsAreRejected() {
    ValueVector longs = TestVectors.int64(state, governor, scope, 1L, 2L);
    ValueVector dates = TestVectors.int32(state, governor, scope, 1, 2);
    try (ValueVector out = output()) {
      VectorView view = out.openWriteView(0, 4);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              VectorKeyEquality.equalsAt(
                  VectorHashFunctionsTest.typeOf(longs),
                  longs,
                  positions(0, 2),
                  longs,
                  positions(0, 1),
                  2,
                  false,
                  view));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              VectorKeyEquality.equalsAt(
                  VectorHashFunctionsTest.typeOf(longs),
                  longs,
                  positions(0, 1),
                  dates,
                  positions(0, 1),
                  2,
                  false,
                  view));
      for (PhysicalTypeId keyType :
          new PhysicalTypeId[] {
            PhysicalTypeId.DOUBLE, PhysicalTypeId.UINT64, PhysicalTypeId.INT32
          }) {
        assertThrows(
            IllegalArgumentException.class,
            () ->
                VectorKeyEquality.equalsAt(
                    keyType, longs, positions(0, 1), longs, positions(0, 1), 2, false, view));
      }
    } finally {
      longs.close();
      dates.close();
    }
  }

  @Test
  @Timeout(120)
  void steadyStateEqualityAllocatesOnlyTheViewShells() {
    Long[] values = new Long[CAPACITY];
    int[] reversed = new int[CAPACITY];
    for (int i = 0; i < CAPACITY; i++) {
      values[i] = i % 5 == 0 ? null : (long) (i % 9);
      reversed[i] = CAPACITY - 1 - i;
    }
    ValueVector keys = TestVectors.int64(state, governor, scope, values);
    MemorySegment forward = positions(range(CAPACITY));
    MemorySegment backward = positions(reversed);
    try (ValueVector out = output()) {
      VectorView view = out.openWriteView(0, CAPACITY);
      AllocationBudget.assertAtMost(
          "key equality",
          128,
          () ->
              VectorKeyEquality.equalsAt(
                  VectorHashFunctionsTest.typeOf(keys),
                  keys,
                  forward,
                  keys,
                  backward,
                  CAPACITY,
                  true,
                  view));
    } finally {
      keys.close();
    }
  }

  private ValueVector output() {
    return ValueVector.allocate(
        VectorLayout.booleanLayout(false), CAPACITY, state, governor, scope);
  }

  private static void assertResults(VectorView view, boolean... expected) {
    for (int i = 0; i < expected.length; i++) {
      assertEquals(expected[i], view.getBoolean(i), "pair " + i);
    }
  }

  private static MemorySegment positions(int... values) {
    MemorySegment segment = MemorySegment.ofArray(new byte[values.length * 4]);
    for (int i = 0; i < values.length; i++) {
      segment.set(INT_LE, (long) i << 2, values[i]);
    }
    return segment;
  }

  private static int[] range(int count) {
    int[] out = new int[count];
    for (int i = 0; i < count; i++) {
      out[i] = i;
    }
    return out;
  }
}
