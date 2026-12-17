package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * UTF-8 offset entries above the last appended row are written only when something exposes them,
 * yet every exposure reads monotonic offsets whose unwritten rows are empty: views over a wider
 * window, slices, the raw segment, appends after a reset over stale entries, and bulk appends
 * through the bounded append segment.
 */
class Utf8OffsetTailTest {

  private static final int CAPACITY = 64;

  private static byte[] utf8(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static String read(VectorView view, int row) {
    long start = view.utf8Start(row);
    byte[] bytes =
        view.data().asSlice(start, view.utf8End(row) - start).toArray(ValueLayout.JAVA_BYTE);
    return new String(bytes, StandardCharsets.UTF_8);
  }

  private static void assertMonotonic(MemorySegment offsets, int entries) {
    long previous = 0;
    for (int entry = 0; entry < entries; entry++) {
      long current = offsets.get(NativeLayouts.LE_INT, (long) entry << 2) & 0xFFFFFFFFL;
      assertTrue(current >= previous, "offset entry " + entry);
      previous = current;
    }
  }

  @Test
  void unwrittenRowsReadEmptyThroughEveryExposure() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(CAPACITY, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.utf8(), CAPACITY, state, governor, scope);
      // A first batch writes long values into every row, leaving large stale offsets behind.
      vector.setBaseAndCount(0, CAPACITY);
      for (int row = 0; row < CAPACITY; row++) {
        vector.appendUtf8(row, utf8("stale-" + row));
      }
      vector.resetForBatch(2);
      vector.setBaseAndCount(0, 2);
      vector.appendUtf8(0, utf8("a"));
      vector.appendUtf8(1, utf8("bc"));
      // A wider window exposes rows never appended in this batch: they are empty.
      vector.setBaseAndCount(0, 10);
      VectorView view = vector.view();
      assertEquals("a", read(view, 0));
      assertEquals("bc", read(view, 1));
      for (int row = 2; row < 10; row++) {
        assertEquals("", read(view, row), "row " + row);
      }
      try (ValueVector slice = vector.slice(1, 20)) {
        VectorView sliced = slice.view();
        assertEquals("bc", read(sliced, 0));
        assertEquals("", read(sliced, 19));
      }
      assertMonotonic(vector.offsetData(), CAPACITY + 1);
      vector.close();
    }
  }

  @Test
  void bulkAppendsThroughTheBoundedSegmentStayMonotonic() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(CAPACITY, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.utf8(), CAPACITY, state, governor, scope);
      for (int batch = 0; batch < 3; batch++) {
        vector.resetForBatch(CAPACITY);
        vector.setBaseAndCount(0, 6);
        vector.appendUtf8(0, utf8("x" + batch));
        // Rows 1..4 in one reservation: "", "yy", "", "zzz".
        long cursor = vector.reserveUtf8(1, 5);
        MemorySegment ends = vector.utf8AppendOffsets(5);
        MemorySegment data = vector.dataSnapshot();
        data.set(ValueLayout.JAVA_BYTE, cursor, (byte) 'y');
        data.set(ValueLayout.JAVA_BYTE, cursor + 1, (byte) 'y');
        for (int i = 0; i < 3; i++) {
          data.set(ValueLayout.JAVA_BYTE, cursor + 2 + i, (byte) 'z');
        }
        ends.set(NativeLayouts.LE_INT, 2L << 2, (int) cursor);
        ends.set(NativeLayouts.LE_INT, 3L << 2, (int) cursor + 2);
        ends.set(NativeLayouts.LE_INT, 4L << 2, (int) cursor + 2);
        ends.set(NativeLayouts.LE_INT, 5L << 2, (int) cursor + 5);
        vector.commitUtf8(1, 4);
        vector.appendUtf8(5, utf8("w"));
        VectorView view = vector.view();
        assertEquals("x" + batch, read(view, 0));
        assertEquals("", read(view, 1));
        assertEquals("yy", read(view, 2));
        assertEquals("", read(view, 3));
        assertEquals("zzz", read(view, 4));
        assertEquals("w", read(view, 5));
      }
      assertMonotonic(vector.offsetData(), CAPACITY + 1);
      vector.close();
    }
  }

  @Test
  void aSparseCommitFillsTheGapsAndChecksTheWrittenRows() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(CAPACITY, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.utf8(), CAPACITY, state, governor, scope);
      for (int batch = 0; batch < 2; batch++) {
        vector.resetForBatch(CAPACITY);
        vector.setBaseAndCount(0, 12);
        long cursor = vector.reserveUtf8(0, 5);
        VectorView write = vector.openWriteView(0, 12);
        // "ab" at row 3, "cde" at row 9; every other row of the window is empty.
        MemorySegment data = write.data();
        for (int i = 0; i < 5; i++) {
          data.set(ValueLayout.JAVA_BYTE, cursor + i, (byte) ('a' + i));
        }
        write.offsets().set(NativeLayouts.LE_INT, 4L << 2, (int) cursor + 2);
        write.offsets().set(NativeLayouts.LE_INT, 10L << 2, (int) cursor + 5);
        vector.commitUtf8Sparse(12, new int[] {3, 9}, 2);
        VectorView view = vector.view();
        for (int row = 0; row < 12; row++) {
          String expected = row == 3 ? "ab" : row == 9 ? "cde" : "";
          assertEquals(expected, read(view, row), "batch " + batch + " row " + row);
        }
        assertMonotonic(vector.offsetData(), CAPACITY + 1);
      }
      vector.resetForBatch(CAPACITY);
      vector.setBaseAndCount(0, 4);
      vector.reserveUtf8(0, 0);
      assertThrows(
          IllegalStateException.class, () -> vector.commitUtf8Sparse(4, new int[] {2, 1}, 2));
      vector.close();
    }
  }

  @Test
  void aSparseCommitFromAnAppendableRowKeepsTheRowsBelow() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(CAPACITY, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.utf8(), CAPACITY, state, governor, scope);
      vector.resetForBatch(CAPACITY);
      vector.setBaseAndCount(0, 5);
      long cursor = vector.reserveUtf8(2, 2);
      VectorView write = vector.openWriteView(2, 5);
      write.data().set(ValueLayout.JAVA_BYTE, cursor, (byte) 'x');
      write.data().set(ValueLayout.JAVA_BYTE, cursor + 1, (byte) 'y');
      write.offsets().set(NativeLayouts.LE_INT, 3L << 2, (int) cursor + 1);
      write.offsets().set(NativeLayouts.LE_INT, 5L << 2, (int) cursor + 2);
      vector.commitUtf8Sparse(2, 5, new int[] {2, 4}, 2);
      assertTrue(vector.utf8AppendableAt(5), "the row after the window is appendable");
      assertTrue(vector.utf8AppendableAt(9), "every later row is appendable");
      assertEquals(false, vector.utf8AppendableAt(4), "a written row is not appendable");
      // A second commit appends at row 9; rows 0-4 keep their values, rows 5-8 read empty.
      vector.setBaseAndCount(0, 10);
      long next = vector.reserveUtf8(9, 3);
      VectorView more = vector.openWriteView(9, 10);
      for (int i = 0; i < 3; i++) {
        more.data().set(ValueLayout.JAVA_BYTE, next + i, (byte) ('p' + i));
      }
      more.offsets().set(NativeLayouts.LE_INT, 10L << 2, (int) next + 3);
      vector.commitUtf8Sparse(9, 10, new int[] {9}, 1);
      VectorView view = vector.view();
      String[] expected = {"", "", "x", "", "y", "", "", "", "", "pqr"};
      for (int row = 0; row < expected.length; row++) {
        assertEquals(expected[row], read(view, row), "row " + row);
      }
      assertMonotonic(vector.offsetData(), CAPACITY + 1);
      vector.setBaseAndCount(0, 12);
      vector.reserveUtf8(11, 0);
      assertThrows(
          IllegalStateException.class, () -> vector.commitUtf8Sparse(11, 12, new int[] {10}, 1));
      vector.close();
    }
  }
}
