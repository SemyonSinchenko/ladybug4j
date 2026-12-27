package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Validated batch views, the may-have-nulls flag, and primitive internal-ID access. */
class VectorViewTest {

  private static final int CAPACITY = 300;

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  private final List<AutoCloseable> opened = new ArrayList<>();

  private ValueVector allocate(VectorLayout layout, MemoryScope scope) {
    DataChunkState state = DataChunkState.create(CAPACITY, governor, scope);
    ValueVector vector = ValueVector.allocate(layout, CAPACITY, state, governor, scope);
    opened.add(state::close);
    opened.add(vector);
    return vector;
  }

  /** Closes the test's vectors and states before their scope reports leaks. */
  private void closeOpened() throws Exception {
    for (int i = opened.size() - 1; i >= 0; i--) {
      opened.get(i).close();
    }
    opened.clear();
  }

  @Test
  void fixedWidthViewMatchesAccessorsOverDenseNullTailAndSlicedWindows() throws Exception {
    try (MemoryScope scope = MemoryScope.create("view", ScopeRole.WORKER)) {
      ValueVector longs = allocate(VectorLayout.fixedWidth(8, true), scope);
      ValueVector shorts = allocate(VectorLayout.fixedWidth(2, true), scope);
      ValueVector bytes = allocate(VectorLayout.fixedWidth(1, false), scope);
      ValueVector booleans = allocate(VectorLayout.booleanLayout(true), scope);
      for (int row = 0; row < CAPACITY; row++) {
        longs.setLong(row, row * 1_000_003L - 7);
        shorts.setShort(row, (short) (row * 31));
        bytes.setByte(row, (byte) row);
        booleans.setBoolean(row, row % 3 == 0);
        if (row % 7 == 2) {
          longs.setNull(row);
          shorts.setNull(row);
          booleans.setNull(row);
        }
      }
      // Dense with nulls; a tail that is not a multiple of 8 or 64 rows.
      for (int count : new int[] {0, 1, 63, 64, 65, 200, CAPACITY}) {
        for (ValueVector vector : List.of(longs, shorts, bytes, booleans)) {
          vector.setBaseAndCount(0, count);
          assertViewMatches(vector);
        }
      }
      // Sliced windows starting at rows that are not multiples of 8.
      for (int start : new int[] {1, 3, 13, 77}) {
        for (ValueVector vector : List.of(longs, shorts, bytes, booleans)) {
          vector.setBaseAndCount(0, CAPACITY);
          try (ValueVector slice = vector.slice(start, 150)) {
            VectorView view = slice.view();
            assertEquals(start, view.validityBitOffset());
            assertViewMatches(slice);
          }
        }
      }
      closeOpened();
    }
  }

  @Test
  void utf8AndInternalIdViewsMatchAccessors() throws Exception {
    try (MemoryScope scope = MemoryScope.create("view", ScopeRole.WORKER)) {
      ValueVector strings = allocate(VectorLayout.utf8(true), scope);
      ValueVector ids = allocate(VectorLayout.internalId(), scope);
      for (int row = 0; row < CAPACITY; row++) {
        strings.appendUtf8(row, ("v" + row).repeat(row % 4).getBytes(StandardCharsets.UTF_8));
        ids.setId(row, new InternalId(row % 5, row * 11L));
      }
      strings.setBaseAndCount(0, CAPACITY);
      ids.setBaseAndCount(0, CAPACITY);
      try (ValueVector stringSlice = strings.slice(5, 100);
          ValueVector idSlice = ids.slice(9, 100)) {
        for (ValueVector vector : List.of(strings, ids, stringSlice, idSlice)) {
          assertViewMatches(vector);
        }
      }
      closeOpened();
    }
  }

  @Test
  void viewsOfStaleClosedOrOverCountVectorsAreRejected() throws Exception {
    try (MemoryScope scope = MemoryScope.create("view", ScopeRole.QUERY)) {
      ValueVector closed = allocate(VectorLayout.fixedWidth(8, false), scope);
      closed.close();
      assertThrows(IllegalStateException.class, closed::view);

      ValueVector strings = allocate(VectorLayout.utf8(false), scope);
      strings.appendUtf8(0, "abc".getBytes(StandardCharsets.UTF_8));
      strings.setBaseAndCount(0, 2);
      // A raw write corrupting the terminal offset past the data region.
      strings.offsetData().set(NativeLayouts.LE_INT, 8, Integer.MAX_VALUE);
      assertThrows(IllegalStateException.class, strings::view);

      try (DataChunkPool pool = DataChunkPool.create("views", 1, CAPACITY, governor, scope)) {
        PooledBatch batch = pool.acquire(List.of(VectorLayout.fixedWidth(8, true)));
        ValueVector borrowed = batch.chunk().vector(0);
        VectorView view = borrowed.view();
        assertEquals(CAPACITY, view.count());
        batch.close();
        assertThrows(IllegalStateException.class, borrowed::view);
        assertThrows(IllegalStateException.class, () -> borrowed.openWriteView(0, 1));
      }
      closeOpened();
    }
  }

  @Test
  void writeViewsAreBoundedAndMarkNulls() throws Exception {
    try (MemoryScope scope = MemoryScope.create("view", ScopeRole.WORKER)) {
      ValueVector longs = allocate(VectorLayout.fixedWidth(8, true), scope);
      assertThrows(IndexOutOfBoundsException.class, () -> longs.openWriteView(0, CAPACITY + 1));
      assertThrows(IndexOutOfBoundsException.class, () -> longs.openWriteView(5, 4));
      VectorView write = longs.openWriteView(10, 20);
      assertEquals(10, write.base());
      assertEquals(10, write.count());
      for (int row = 0; row < write.count(); row++) {
        write.setLong(row, row);
      }
      assertFalse(longs.mayHaveNulls());
      write.setNull(4);
      assertTrue(longs.mayHaveNulls());
      longs.setBaseAndCount(0, 20);
      assertEquals(3, longs.getLong(13));
      assertTrue(longs.isNull(14));
      closeOpened();
    }
  }

  @Test
  void clearFlagImpliesAllValidBitsAndEveryNullPathSetsIt() throws Exception {
    try (MemoryScope scope = MemoryScope.create("flags", ScopeRole.WORKER)) {
      ValueVector vector = allocate(VectorLayout.fixedWidth(4, true), scope);
      vector.setBaseAndCount(0, CAPACITY);
      assertClearFlagMeansAllValid(vector);

      vector.setNull(17);
      assertTrue(vector.mayHaveNulls());
      vector.setNonNull(17);
      assertTrue(vector.mayHaveNulls(), "the flag stays conservative");
      vector.resetForReuse();
      vector.setBaseAndCount(0, CAPACITY);
      assertClearFlagMeansAllValid(vector);

      // Raw validity access is assumed to write nulls.
      vector.validityData();
      assertTrue(vector.mayHaveNulls());
      vector.resetForReuse();
      assertFalse(vector.mayHaveNulls());

      // Producer declaration through a write view.
      vector.openWriteView(0, 10).declareMayHaveNulls();
      assertTrue(vector.mayHaveNulls());
      vector.resetForReuse();

      // Native null-mask import decides the flag from the imported bits.
      MemorySegment noNulls = MemorySegment.ofArray(new long[5]);
      vector.importNativeNullMask(noNulls, 3, 0, CAPACITY);
      vector.setBaseAndCount(0, CAPACITY);
      assertClearFlagMeansAllValid(vector);
      MemorySegment oneNull = MemorySegment.ofArray(new long[5]);
      Validity.setValid(oneNull, 3 + 250);
      vector.importNativeNullMask(oneNull, 3, 0, CAPACITY);
      assertTrue(vector.mayHaveNulls());
      assertTrue(vector.isNull(250));
      assertFalse(vector.isNull(249));

      // Slices share the flag with their parent in both directions.
      vector.resetForReuse();
      vector.setBaseAndCount(0, CAPACITY);
      try (ValueVector slice = vector.slice(3, 100)) {
        assertFalse(slice.mayHaveNulls());
        vector.setNull(50);
        assertTrue(slice.mayHaveNulls());
      }
      closeOpened();
    }
  }

  @Test
  void pooledBorrowStartsEachBatchWithACleanFlag() throws Exception {
    try (MemoryScope scope = MemoryScope.create("pool", ScopeRole.QUERY);
        DataChunkPool pool = DataChunkPool.create("flags", 1, 64, governor, scope)) {
      PooledBatch first = pool.acquire(List.of(VectorLayout.fixedWidth(8, true)));
      first.chunk().vector(0).setNull(5);
      assertTrue(first.chunk().vector(0).mayHaveNulls());
      first.close();
      PooledBatch second = pool.acquire();
      ValueVector reused = second.chunk().vector(0);
      assertFalse(reused.mayHaveNulls());
      assertClearFlagMeansAllValid(reused);
      second.close();
      closeOpened();
    }
  }

  @Test
  void primitiveIdAccessAgreesWithObjectsAndBulkCopiesSlices() throws Exception {
    try (MemoryScope scope = MemoryScope.create("ids", ScopeRole.WORKER)) {
      ValueVector source = allocate(VectorLayout.internalId(), scope);
      ValueVector target = allocate(VectorLayout.internalId(), scope);
      for (int row = 0; row < CAPACITY; row++) {
        source.setId(row, new InternalId(row & 3, 1_000L + row));
      }
      for (int row = 0; row < CAPACITY; row++) {
        InternalId id = source.getId(row);
        assertEquals(id.tableId(), source.tableIdAt(row));
        assertEquals(id.offset(), source.offsetAt(row));
      }
      try (ValueVector sourceSlice = source.slice(3, 101);
          ValueVector targetSlice = target.slice(7, 120)) {
        ValueVector.copyIds(sourceSlice, 1, targetSlice, 5, 99);
        for (int i = 0; i < 99; i++) {
          assertEquals(source.tableIdAt(4 + i), target.tableIdAt(12 + i));
          assertEquals(source.offsetAt(4 + i), target.offsetAt(12 + i));
        }
        assertEquals(0, target.offsetAt(11), "rows before the copy stay untouched");
        assertEquals(0, target.offsetAt(111), "rows after the copy stay untouched");
        assertThrows(
            IndexOutOfBoundsException.class,
            () -> ValueVector.copyIds(sourceSlice, 3, targetSlice, 0, 99));
        assertThrows(
            IndexOutOfBoundsException.class,
            () -> ValueVector.copyIds(sourceSlice, 0, targetSlice, 30, 91));
      }
      ValueVector longs = allocate(VectorLayout.fixedWidth(8, false), scope);
      assertThrows(IllegalStateException.class, () -> longs.tableIdAt(0));
      assertThrows(IllegalStateException.class, () -> ValueVector.copyIds(longs, 0, target, 0, 1));
      assertThrows(IndexOutOfBoundsException.class, () -> source.offsetAt(CAPACITY));
      closeOpened();
    }
  }

  @Test
  void rowsPastABatchResetArePublishedAsMaybeNullUntilWrittenValid() throws Exception {
    try (MemoryScope scope = MemoryScope.create("reset-window", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      opened.add(chunk);
      ValueVector longs =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, true), CAPACITY, chunk.state(), governor, scope);
      chunk.setVector(0, longs);

      // The reset clears validity from row 10 up; widening the window without writing validity
      // must not publish those zero bits as "no nulls".
      chunk.reset(10);
      assertFalse(longs.mayHaveNulls());
      VectorView write = longs.openWriteView(0, 40);
      for (int row = 0; row < 40; row++) {
        write.setLong(row, row);
      }
      longs.setBaseAndCount(0, 40);
      assertTrue(longs.mayHaveNulls());
      assertTrue(longs.isNull(10), "the zero bit past the reset count reads as null");

      // fillAllValid writes the bits and keeps the fast path.
      chunk.reset(10);
      longs.openWriteView(0, 40).fillAllValid();
      longs.setBaseAndCount(0, 40);
      assertClearFlagMeansAllValid(longs);

      // Sequential per-row valid writes extend the known-valid prefix as well.
      chunk.reset(0);
      for (int row = 0; row < 25; row++) {
        longs.setNonNull(row);
      }
      longs.setBaseAndCount(0, 25);
      assertClearFlagMeansAllValid(longs);
      VectorView rows = longs.openWriteView(25, 30);
      for (int row = 0; row < rows.count(); row++) {
        rows.setValid(row);
      }
      longs.setBaseAndCount(0, 30);
      assertClearFlagMeansAllValid(longs);
      // A gap is not bridged: rows 30..34 were never written.
      longs.openWriteView(35, 50).fillAllValid();
      longs.setBaseAndCount(0, 50);
      assertTrue(longs.mayHaveNulls());

      // Clearing a publication tail lowers the known-valid prefix too.
      chunk.reset(CAPACITY);
      longs.setBaseAndCount(0, 13);
      longs.clearPublicationTail();
      longs.setBaseAndCount(0, 13);
      assertClearFlagMeansAllValid(longs);
      longs.setBaseAndCount(0, 20);
      assertTrue(longs.mayHaveNulls());
      closeOpened();
    }
  }

  @Test
  void fillAllValidWritesExactlyTheViewRows() throws Exception {
    try (MemoryScope scope = MemoryScope.create("fill", ScopeRole.WORKER)) {
      ValueVector shorts = allocate(VectorLayout.fixedWidth(2, true), scope);
      for (int row = 0; row < CAPACITY; row++) {
        shorts.setNull(row);
      }
      // Unaligned edges and whole words in between.
      shorts.openWriteView(3, 203).fillAllValid();
      for (int row = 0; row < CAPACITY; row++) {
        assertEquals(row >= 3 && row < 203, !shorts.isNull(row), "row " + row);
      }
      shorts.openWriteView(250, 250).fillAllValid();
      assertTrue(shorts.isNull(250), "an empty view writes nothing");
      // Non-nullable layouts have no validity to fill.
      ValueVector bytes = allocate(VectorLayout.fixedWidth(1, false), scope);
      bytes.openWriteView(0, CAPACITY).fillAllValid();
      assertFalse(bytes.mayHaveNulls());
      closeOpened();
    }
  }

  @Test
  void writeViewsOverSlicesAreRejected() throws Exception {
    try (MemoryScope scope = MemoryScope.create("slice-write", ScopeRole.WORKER)) {
      ValueVector longs = allocate(VectorLayout.fixedWidth(8, true), scope);
      longs.setBaseAndCount(0, CAPACITY);
      try (ValueVector slice = longs.slice(200, 50)) {
        // The slice's capacity is its 50-row window while its base is buffer row 200: a bound
        // mixing the two would admit rows past the buffer, so slices are read-only windows.
        IllegalStateException rejected =
            assertThrows(IllegalStateException.class, () -> slice.openWriteView(0, 10));
        assertTrue(rejected.getMessage().contains("slice"));
        assertEquals(50, slice.view().count());
      }
      closeOpened();
    }
  }

  private static void assertClearFlagMeansAllValid(ValueVector vector) {
    VectorView view = vector.view();
    assertFalse(view.mayHaveNulls());
    assertTrue(
        Validity.allValid(
            view.validity(), view.validityBitOffset(), view.validityBitOffset() + view.count()));
  }

  private static void assertViewMatches(ValueVector vector) {
    VectorView view = vector.view();
    assertEquals(vector.count(), view.count());
    assertEquals(vector.base(), view.base());
    if (!view.mayHaveNulls() && vector.layout().nullable()) {
      assertTrue(
          Validity.allValid(view.validity(), view.base(), (long) view.base() + view.count()));
    }
    for (int row = 0; row < view.count(); row++) {
      assertEquals(!vector.isNull(row), view.isValid(row), "validity of row " + row);
      if (vector.layout().nullable()) {
        assertEquals(
            !vector.isNull(row), Validity.isValid(view.validity(), view.validityBitOffset() + row));
      }
      switch (vector.layout().form()) {
        case FIXED_WIDTH -> {
          switch (vector.layout().byteWidth()) {
            case 1 -> assertEquals(vector.getByte(row), view.getByte(row));
            case 2 -> assertEquals(vector.getShort(row), view.getShort(row));
            case 8 -> assertEquals(vector.getLong(row), view.getLong(row));
            default -> throw new AssertionError("width " + vector.layout().byteWidth());
          }
        }
        case BOOLEAN -> assertEquals(vector.getBoolean(row), view.getBoolean(row));
        case UTF8 -> {
          assertEquals(vector.utf8Offset(row), view.utf8Start(row));
          assertEquals(vector.utf8Length(row), view.utf8End(row) - view.utf8Start(row));
        }
        case INTERNAL_ID -> {
          assertEquals(vector.getId(row).tableId(), view.tableIdAt(row));
          assertEquals(vector.getId(row).offset(), view.offsetAt(row));
        }
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED -> throw new AssertionError();
      }
    }
  }
}
