package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorKeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.Int128Definitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.IntervalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Every key equality path agrees with the comparison definitions for every key type (hash-table
 * scenario "Every equality path agrees"): stored-against-probe, probe-against-probe,
 * stored-against-stored, and the vector key-equality kernel, over equal pairs, boundary values,
 * {@code -0.0}/{@code 0.0}, NaNs of several payloads and both signs, and nulls, under join and
 * under grouping equality (grouping makes every NaN equal, join keeps IEEE).
 */
class HashTableEqualityAgreementTest {

  private static final double NEGATIVE_NAN = Double.longBitsToDouble(0xfff8_0000_0000_0000L);
  private static final double PAYLOAD_NAN = Double.longBitsToDouble(0x7ff0_0000_dead_beefL);

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());

  @Test
  @Timeout(300)
  void allFourEqualityPathsAgreeWithTheDefinitions() {
    for (KeyEquality equality : KeyEquality.values()) {
      for (KeyType type : KeyType.values()) {
        agree(equality, type);
      }
    }
  }

  private void agree(KeyEquality equality, KeyType type) {
    try (HashTableFixture fixture = fixture(type.physicalType(), equality)) {
      Object[][] rows = values(type);
      HashTable.WorkerPartitions partitions =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      partitions.openDirectory(1024);
      long[] handles = fixture.findOrAppend(partitions, rows, 0);
      fixture.table.publish(0, partitions);
      fixture.table.finalizeState();
      VectorView[] probe = fixture.load(rows, 0, rows.length);
      ValueVector keys = fixture.keyVectors[0];
      try (Arena arena = Arena.ofConfined();
          ValueVector out =
              ValueVector.allocate(
                  VectorLayout.booleanLayout(false),
                  TestPlans.capacity(),
                  fixture.chunk.state(),
                  governor,
                  fixture.scope)) {
        for (int left = 0; left < rows.length; left++) {
          for (int right = 0; right < rows.length; right++) {
            boolean expected = expected(equality, type, rows[left][0], rows[right][0]);
            String pair = equality + " " + type + " (" + left + ", " + right + ")";
            assertEquals(
                expected,
                fixture.table.keyEquals(
                    0, handles[left], fixture.table.keyShape(0), probe[0], right, fixture.nested),
                "stored-vector " + pair);
            assertEquals(
                expected,
                fixture.table.probeKeyEquals(
                    0, fixture.table.keyShape(0), probe[0], left, right, fixture.nested),
                "probe-probe " + pair);
            assertEquals(
                expected,
                fixture.table.entryKeysEqual(handles[left], handles[right], fixture.nested),
                "stored-stored " + pair);
            MemorySegment leftPositions = positions(arena, left);
            MemorySegment rightPositions = positions(arena, right);
            VectorView outView = out.openWriteView(0, 1);
            VectorKeyEquality.equalsAt(
                type, keys, leftPositions, keys, rightPositions, 1, equality, outView);
            assertEquals(expected, outView.getBoolean(0), "vector kernel " + pair);
          }
        }
      }
    }
  }

  private HashTableFixture fixture(PhysicalTypeId type, KeyEquality equality) {
    return new HashTableFixture(
        governor,
        ExecutionOptions.withThreads(1),
        List.of(type),
        equality,
        0,
        false,
        HashTable.NO_ROW_LIMIT,
        false);
  }

  private static MemorySegment positions(Arena arena, int position) {
    MemorySegment segment = arena.allocate(4, 4);
    segment.set(ValueLayout.JAVA_INT_UNALIGNED, 0, position);
    return segment;
  }

  /** The four probe values: a value, an equal value, a different value, and null. */
  private static Object[][] values(KeyType type) {
    return switch (type) {
      case BOOL -> new Object[][] {{true}, {true}, {false}, {null}};
      case INT8 -> new Object[][] {{(long) 5}, {(long) 5}, {(long) 6}, {null}};
      case INT16 -> new Object[][] {{(long) -300}, {(long) -300}, {(long) 300}, {null}};
      case INT32 -> new Object[][] {{(long) 70_000}, {(long) 70_000}, {(long) -70_000}, {null}};
      case INT64 -> new Object[][] {{5_000_000_000L}, {5_000_000_000L}, {-5_000_000_000L}, {null}};
      case UINT8 -> new Object[][] {{(long) 200}, {(long) 200}, {(long) 201}, {null}};
      case UINT16 -> new Object[][] {{(long) 60_000}, {(long) 60_000}, {(long) 1}, {null}};
      case UINT32 -> new Object[][] {{4_000_000_000L}, {4_000_000_000L}, {(long) 1}, {null}};
      case UINT64 -> new Object[][] {{-1L}, {-1L}, {Long.MAX_VALUE}, {null}};
      // Values that share one word with another value.
      case INT128, UINT128 ->
          new Object[][] {
            {new long[] {0, 1}},
            {new long[] {0, 1}},
            {new long[] {1, 1}},
            {null},
            {new long[] {0, 0}},
            {new long[] {1, 0}}
          };
      // Equal values of different spelling, and one that differs only in the raw bytes
      // of a sub-day carry.
      case INTERVAL ->
          new Object[][] {
            {new long[] {IntervalMath.word0(1, 0), 0}},
            {new long[] {IntervalMath.word0(0, 30), 0}},
            {new long[] {IntervalMath.word0(0, 31), 0}},
            {null},
            {new long[] {0, 720 * 3_600_000_000L}},
            {new long[] {IntervalMath.word0(0, 29), 86_400_000_000L}}
          };
      case FLOAT, DOUBLE ->
          new Object[][] {
            {-0.0d}, {0.0d}, {1.5d}, {null}, {Double.NaN}, {NEGATIVE_NAN}, {PAYLOAD_NAN}
          };
      case STRING -> new Object[][] {{"ab"}, {"ab"}, {"abc"}, {null}, {""}, {""}};
      case INTERNAL_ID ->
          new Object[][] {
            {new long[] {1, 2}},
            {new long[] {1, 2}},
            {new long[] {2, 1}},
            {null},
            {new long[] {1, 2}},
            {new long[] {1, 2}}
          };
    };
  }

  private static boolean expected(KeyEquality equality, KeyType type, Object left, Object right) {
    boolean leftNull = left == null;
    boolean rightNull = right == null;
    if (leftNull || rightNull) {
      return leftNull && rightNull && equality == KeyEquality.GROUPING;
    }
    if (equality == KeyEquality.GROUPING && (type == KeyType.FLOAT || type == KeyType.DOUBLE)) {
      return type == KeyType.FLOAT
          ? ComparisonDefinitions.groupingEqualsFloat(
              (float) (double) (Double) left, (float) (double) (Double) right)
          : ComparisonDefinitions.groupingEqualsDouble((Double) left, (Double) right);
    }
    return switch (type) {
      case BOOL -> ComparisonDefinitions.equalsBool((Boolean) left, (Boolean) right);
      case INT8, UINT8 ->
          ComparisonDefinitions.equalsInt64((byte) (long) (Long) left, (byte) (long) (Long) right);
      case INT16, UINT16 ->
          ComparisonDefinitions.equalsInt64(
              (short) (long) (Long) left, (short) (long) (Long) right);
      case INT32, UINT32 ->
          ComparisonDefinitions.equalsInt64((int) (long) (Long) left, (int) (long) (Long) right);
      case INT64, UINT64 -> ComparisonDefinitions.equalsInt64((Long) left, (Long) right);
      case INT128, UINT128 ->
          Int128Definitions.equalsInt128(
              ((long[]) left)[0], ((long[]) left)[1], ((long[]) right)[0], ((long[]) right)[1]);
      case INTERVAL ->
          IntervalDefinitions.equalsInterval(
              ((long[]) left)[0], ((long[]) left)[1], ((long[]) right)[0], ((long[]) right)[1]);
      case FLOAT ->
          ComparisonDefinitions.equalsFloat(
              (float) (double) (Double) left, (float) (double) (Double) right);
      case DOUBLE -> ComparisonDefinitions.equalsDouble((Double) left, (Double) right);
      case STRING ->
          ComparisonDefinitions.equalsString(
              MemorySegment.ofArray(((String) left).getBytes(StandardCharsets.UTF_8)),
              0,
              ((String) left).getBytes(StandardCharsets.UTF_8).length,
              MemorySegment.ofArray(((String) right).getBytes(StandardCharsets.UTF_8)),
              0,
              ((String) right).getBytes(StandardCharsets.UTF_8).length);
      case INTERNAL_ID ->
          ComparisonDefinitions.equalsInternalId(
              ((long[]) left)[0], ((long[]) left)[1], ((long[]) right)[0], ((long[]) right)[1]);
    };
  }
}
