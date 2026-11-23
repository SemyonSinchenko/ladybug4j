package io.github.semyonsinchenko.ladybug4j.function.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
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
            KeyEquality.JOIN,
            view);
        assertResults(view, true, false, false, false);
        VectorKeyEquality.equalsAt(
            VectorHashFunctionsTest.typeOf(vectors[0]),
            vectors[0],
            identity,
            vectors[1],
            identity,
            4,
            KeyEquality.GROUPING,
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
          KeyEquality.JOIN,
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
                  KeyEquality.JOIN,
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
                  KeyEquality.JOIN,
                  view));
      for (PhysicalTypeId keyType :
          new PhysicalTypeId[] {
            PhysicalTypeId.INT128, PhysicalTypeId.FLOAT, PhysicalTypeId.INT32
          }) {
        assertThrows(
            IllegalArgumentException.class,
            () ->
                VectorKeyEquality.equalsAt(
                    KeyType.of(keyType),
                    longs,
                    positions(0, 1),
                    longs,
                    positions(0, 1),
                    2,
                    KeyEquality.JOIN,
                    view));
      }
    } finally {
      longs.close();
      dates.close();
    }
  }

  @Tag("allocation")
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
                  KeyEquality.GROUPING,
                  view));
    } finally {
      keys.close();
    }
  }

  /**
   * REF-02: for seeded random pairs of every key type, the key-equality kernel on valid pairs
   * agrees with the scalar {@code =} of {@link ScalarFunctions}; integers compare widened, which
   * preserves equality for either signedness.
   */
  @Test
  void keyEqualityAgreesWithTheScalarEqualsOnEveryType() {
    SplittableRandom random = new SplittableRandom(202);
    int rows = CAPACITY;
    int pairs = CAPACITY;
    for (PhysicalTypeId type : KeyHashTest.KEY_TYPES) {
      ValueVector left = KeyHashTest.randomKeys(type, rows, true, random, state, governor, scope);
      ValueVector right = KeyHashTest.randomKeys(type, rows, true, random, state, governor, scope);
      int[] leftRows = new int[pairs];
      int[] rightRows = new int[pairs];
      for (int i = 0; i < pairs; i++) {
        leftRows[i] = random.nextInt(rows);
        rightRows[i] = random.nextInt(rows);
      }
      try (ValueVector out = output()) {
        VectorView view = out.openWriteView(0, pairs);
        VectorKeyEquality.equalsAt(
            KeyType.of(type),
            left,
            positions(leftRows),
            right,
            positions(rightRows),
            pairs,
            KeyEquality.JOIN,
            view);
        VectorView l = left.view();
        VectorView r = right.view();
        int compared = 0;
        int equal = 0;
        for (int i = 0; i < pairs; i++) {
          int a = leftRows[i];
          int b = rightRows[i];
          if (!l.isValid(a) || !r.isValid(b)) {
            assertEquals(false, view.getBoolean(i), type + " null pair " + i);
            continue;
          }
          boolean scalar = scalarEquals(type, l, a, r, b);
          assertEquals(scalar, view.getBoolean(i), type + " pair " + i);
          compared++;
          equal += scalar ? 1 : 0;
        }
        assertTrue(compared > pairs / 3, type + " compared " + compared);
        assertTrue(equal > 0, type + " has equal pairs");
      } finally {
        left.close();
        right.close();
      }
    }
  }

  /**
   * Join equality is IEEE {@code ==}; grouping equality (change 135.17, D2) also makes every NaN,
   * of any sign and payload, equal to every other NaN. {@code -0.0} equals {@code 0.0} under both.
   */
  @Test
  void floatingPointKeysFollowJoinAndGroupingEquality() {
    double[] values = {
      0.0,
      -0.0,
      Double.NaN,
      Double.longBitsToDouble(0xfff8_0000_0000_0000L),
      Double.longBitsToDouble(0x7ff0_0000_dead_beefL),
      1.5
    };
    // (-0.0, 0.0), (NaN, NaN), (0.0, 0.0), (NaN, -NaN), (-NaN, payload NaN), (NaN, 1.5), (1.5, 0.0)
    MemorySegment left = positions(1, 2, 0, 2, 3, 2, 5);
    MemorySegment right = positions(0, 2, 0, 3, 4, 5, 0);
    for (PhysicalTypeId type : new PhysicalTypeId[] {PhysicalTypeId.DOUBLE, PhysicalTypeId.FLOAT}) {
      ValueVector keys =
          ValueVector.allocate(
              VectorLayout.forPhysicalType(type), CAPACITY, state, governor, scope);
      keys.setBaseAndCount(0, values.length);
      VectorView write = keys.openWriteView(0, values.length);
      for (int row = 0; row < values.length; row++) {
        write.setValid(row);
        if (type == PhysicalTypeId.DOUBLE) {
          write.setDouble(row, values[row]);
        } else {
          write.setFloat(row, (float) values[row]);
        }
      }
      try (ValueVector out = output()) {
        VectorView view = out.openWriteView(0, 7);
        VectorKeyEquality.equalsAt(
            KeyType.of(type), keys, left, keys, right, 7, KeyEquality.JOIN, view);
        assertResults(view, true, false, true, false, false, false, false);
        VectorKeyEquality.equalsAt(
            KeyType.of(type), keys, left, keys, right, 7, KeyEquality.GROUPING, view);
        assertResults(view, true, true, true, true, true, false, false);
      } finally {
        keys.close();
      }
    }
  }

  /**
   * Change 123, spec scenario "128-bit key equality": the pairs (2^64, 2^64), (2^64, 0) and (1,
   * 2^64 + 1), which share a low or high word, compare true, false and false for both 128-bit key
   * types.
   */
  @Test
  void oneHundredTwentyEightBitKeysCompareBothWords() {
    for (KeyType type : new KeyType[] {KeyType.INT128, KeyType.UINT128}) {
      ValueVector keys =
          ValueVector.allocate(
              VectorLayout.forPhysicalType(type.physicalType()), CAPACITY, state, governor, scope);
      keys.setBaseAndCount(0, 4);
      VectorView write = keys.openWriteView(0, 4);
      long[][] words = {{0, 1}, {0, 0}, {1, 0}, {1, 1}};
      for (int row = 0; row < words.length; row++) {
        write.setValid(row);
        write.setInt128(row, words[row][0], words[row][1]);
      }
      try (ValueVector out = output()) {
        VectorView view = out.openWriteView(0, 3);
        VectorKeyEquality.equalsAt(
            type,
            keys,
            positions(0, 0, 2),
            keys,
            positions(0, 1, 3),
            3,
            KeyEquality.GROUPING,
            view);
        assertResults(view, true, false, false);
      } finally {
        keys.close();
      }
    }
  }

  /**
   * Change 124, spec scenario "Timestamp key equality": the {@code TIMESTAMP_NS} pairs (1500, 1500)
   * and (1500, 1000) compare true and false through the key type a timestamp shape selects,
   * although 1500 and 1000 have the same native text.
   */
  @Test
  void timestampKeysCompareTheirStoredValues() {
    KeyType type =
        io.github.semyonsinchenko.ladybug4j.function.row.KeyShape.of(
                io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.of(
                    io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId
                        .TIMESTAMP_NS))
            .scalar();
    assertEquals(KeyType.INT64, type);
    ValueVector keys =
        TestVectors.integers(state, governor, scope, Long.BYTES, 1500L, 1500L, 1000L);
    try (ValueVector out = output()) {
      VectorView view = out.openWriteView(0, 2);
      VectorKeyEquality.equalsAt(
          type, keys, positions(0, 0), keys, positions(1, 2), 2, KeyEquality.GROUPING, view);
      assertResults(view, true, false);
    } finally {
      keys.close();
    }
  }

  private static boolean scalarEquals(
      PhysicalTypeId type, VectorView l, int a, VectorView r, int b) {
    ScalarImplementation eq = ScalarImplementation.EQUALS;
    return switch (type) {
      case BOOL -> ScalarFunctions.compareBool(eq, l.getBoolean(a), r.getBoolean(b));
      case INT8 -> ScalarFunctions.compareInt64(eq, l.getByte(a), r.getByte(b));
      case INT16 -> ScalarFunctions.compareInt64(eq, l.getShort(a), r.getShort(b));
      case INT32 -> ScalarFunctions.compareDate(eq, l.getInt(a), r.getInt(b));
      case INT64, UINT64 -> ScalarFunctions.compareInt64(eq, l.getLong(a), r.getLong(b));
      case UINT8 ->
          ScalarFunctions.compareInt64(
              eq, Byte.toUnsignedLong(l.getByte(a)), Byte.toUnsignedLong(r.getByte(b)));
      case UINT16 ->
          ScalarFunctions.compareInt64(
              eq, Short.toUnsignedLong(l.getShort(a)), Short.toUnsignedLong(r.getShort(b)));
      case UINT32 ->
          ScalarFunctions.compareInt64(
              eq, Integer.toUnsignedLong(l.getInt(a)), Integer.toUnsignedLong(r.getInt(b)));
      case FLOAT -> ScalarFunctions.compareFloat(eq, l.getFloat(a), r.getFloat(b));
      case DOUBLE -> ScalarFunctions.compareDouble(eq, l.getDouble(a), r.getDouble(b));
      case STRING ->
          ScalarFunctions.compareBytes(
                  l.data(),
                  l.utf8Start(a),
                  (int) (l.utf8End(a) - l.utf8Start(a)),
                  r.data(),
                  r.utf8Start(b),
                  (int) (r.utf8End(b) - r.utf8Start(b)))
              == 0;
      case INTERNAL_ID ->
          ScalarFunctions.compareInternalId(
              eq, l.tableIdAt(a), l.offsetAt(a), r.tableIdAt(b), r.offsetAt(b));
      default -> throw new AssertionError(type);
    };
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
