package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The {@code INT128} execution layout: 16 little-endian bytes of two's complement, low word first,
 * read and written as two 64-bit words.
 */
class Int128VectorTest {

  /**
   * {@code -2^127}, {@code -1}, {@code 0}, {@code 1}, {@code 2^64}, {@code 2^127 - 1}: low, high.
   */
  private static final long[][] BOUNDARIES = {
    {0L, Long.MIN_VALUE}, {-1L, -1L}, {0L, 0L}, {1L, 0L}, {0L, 1L}, {-1L, Long.MAX_VALUE},
  };

  private static final VectorLayout LAYOUT = VectorLayout.forPhysicalType(PhysicalTypeId.INT128);

  @Test
  void boundaryValuesRoundTrip() {
    try (MemoryScope scope = MemoryScope.create("int128", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      int rows = BOUNDARIES.length + 1;
      DataChunkState state = DataChunkState.create(rows, governor, scope);
      ValueVector vector = ValueVector.allocate(LAYOUT, rows, state, governor, scope);
      for (int row = 0; row < BOUNDARIES.length; row++) {
        vector.setInt128(row, BOUNDARIES[row][0], BOUNDARIES[row][1]);
      }
      vector.setNull(BOUNDARIES.length);
      for (int row = 0; row < BOUNDARIES.length; row++) {
        assertEquals(BOUNDARIES[row][0], vector.int128Low(row), "low " + row);
        assertEquals(BOUNDARIES[row][1], vector.int128High(row), "high " + row);
        assertFalse(vector.isNull(row), "valid " + row);
      }
      assertTrue(vector.isNull(BOUNDARIES.length));

      vector.setBaseAndCount(0, rows);
      VectorView view = vector.view();
      for (int row = 0; row < BOUNDARIES.length; row++) {
        assertEquals(BOUNDARIES[row][0], view.int128Low(row), "view low " + row);
        assertEquals(BOUNDARIES[row][1], view.int128High(row), "view high " + row);
      }
      vector.close();
    }
  }

  @Test
  void slicedUnalignedViewReadsFromTheBoundedSlice() {
    try (MemoryScope scope = MemoryScope.create("int128", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector = ValueVector.allocate(LAYOUT, 8, state, governor, scope);
      for (int row = 0; row < 8; row++) {
        vector.setInt128(row, row * 3L, -row);
      }
      vector.setNull(4);
      long copiedBefore = metrics.snapshot().totalCopiedBytes();

      // Row 3 starts at byte 48 and validity bit 3: not byte-aligned for the bitmap.
      ValueVector slice = vector.slice(3, 3);
      assertEquals(vector.dataSnapshot().address(), slice.dataSnapshot().address());
      assertEquals(3, slice.capacity());
      assertEquals(9L, slice.int128Low(0));
      assertEquals(-3L, slice.int128High(0));
      assertTrue(slice.isNull(1));
      assertEquals(15L, slice.int128Low(2));
      assertEquals(-5L, slice.int128High(2));
      VectorView view = slice.view();
      assertEquals(9L, view.int128Low(0));
      assertEquals(-5L, view.int128High(2));
      assertEquals(copiedBefore, metrics.snapshot().totalCopiedBytes(), "no copy");
      slice.close();
      vector.close();
    }
  }

  @Test
  void nativeByteOrderIsLowWordFirstLittleEndian() {
    try (MemoryScope scope = MemoryScope.create("int128", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(1, governor, scope);
      ValueVector vector = ValueVector.allocate(LAYOUT, 1, state, governor, scope);
      // 2^64 + 2.
      vector.setInt128(0, 2L, 1L);
      MemorySegment data = vector.dataSnapshot();
      byte[] bytes = new byte[16];
      MemorySegment.copy(data, ValueLayout.JAVA_BYTE, 0, bytes, 0, 16);
      assertArrayEquals(new byte[] {2, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0}, bytes);
      vector.close();
    }
  }

  @Test
  @Timeout(120)
  void steadyStateWriteReadLoopAllocatesNothing() {
    try (MemoryScope scope = MemoryScope.create("int128", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      int rows = 1024;
      DataChunkState state = DataChunkState.create(rows, governor, scope);
      ValueVector vector = ValueVector.allocate(LAYOUT, rows, state, governor, scope);
      vector.setBaseAndCount(0, rows);
      VectorView view = vector.openWriteView(0, rows);
      long[] sink = new long[1];
      Runnable batch =
          () -> {
            for (int row = 0; row < rows; row++) {
              view.setInt128(row, row, -row);
            }
            long sum = 0;
            for (int row = 0; row < rows; row++) {
              sum += view.int128Low(row) ^ view.int128High(row);
              sum += vector.int128Low(row) + vector.int128High(row);
            }
            sink[0] += sum;
          };
      AllocationBudget.assertAtMost("INT128 write/read batch of " + rows + " values", 0, batch);
      vector.close();
    }
  }
}
