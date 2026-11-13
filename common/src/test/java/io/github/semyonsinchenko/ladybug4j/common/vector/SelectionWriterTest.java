package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.lang.foreign.MemorySegment;
import java.nio.ByteOrder;
import java.util.List;
import java.util.stream.IntStream;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorSpecies;
import org.junit.jupiter.api.Test;

/** In-place selection refinement through the batch state's writer and readable segments. */
class SelectionWriterTest {

  private static final int CAPACITY = 200;

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  @Test
  void refinesEveryFormIntoEveryForm() {
    int[] start = IntStream.range(0, 150).filter(i -> i % 3 != 1).toArray();
    for (SelectionForm source : SelectionForm.values()) {
      for (SelectionForm target : List.of(SelectionForm.INDEXED, SelectionForm.BITMASK)) {
        try (MemoryScope scope = MemoryScope.create("refine", ScopeRole.WORKER)) {
          DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
          SelectionVector caller = install(chunk, source, start, scope);
          SelectionVector before = chunk.state().selection();
          int[] expected =
              source == SelectionForm.ALL
                  ? IntStream.range(0, 150).filter(i -> i % 2 == 0).toArray()
                  : IntStream.of(start).filter(i -> i % 2 == 0).toArray();
          refineEven(chunk, target, 150);
          SelectionVector after = chunk.state().selection();
          assertNotSame(before, after);
          assertEquals(target, after.form());
          assertArrayEquals(expected, positions(after), source + " -> " + target);
          assertEquals(expected.length, chunk.rowCount(), "an unflat count follows the selection");
          chunk.validateForPublication();
          // Refine the written selection again: the two scratches alternate.
          refineEven(chunk, target == SelectionForm.INDEXED ? SelectionForm.BITMASK : target, 150);
          assertArrayEquals(expected, positions(chunk.state().selection()));
          chunk.close();
          if (caller != null) {
            assertTrue(!caller.isClosed(), "a caller-installed selection is never closed");
            caller.close();
          }
        }
      }
    }
  }

  @Test
  void invalidWritesKeepThePreviousSelection() {
    try (MemoryScope scope = MemoryScope.create("invalid", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.reset(100);
      SelectionVector installed = chunk.state().selection();
      SelectionWriter writer = chunk.selectionWriter();
      for (int[] bad :
          new int[][] {{5, 3}, {4, 4}, {-1, 2}, {1, 100}, {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10}}) {
        MemorySegment positions = writer.beginIndexed(100, 10);
        int written = Math.min(bad.length, (int) (positions.byteSize() >>> 2));
        for (int i = 0; i < written; i++) {
          positions.set(NativeLayouts.LE_INT, (long) i << 2, bad[i]);
        }
        assertThrows(IllegalArgumentException.class, () -> writer.publishIndexed(bad.length));
        assertSame(installed, chunk.state().selection());
        assertEquals(SelectionForm.ALL, installed.form());
        assertEquals(100, installed.count());
        assertEquals(100, chunk.rowCount());
      }
      assertThrows(IllegalStateException.class, () -> writer.publishIndexed(0));
      assertThrows(IllegalStateException.class, writer::publishBitmask);
      assertThrows(IllegalArgumentException.class, () -> writer.beginIndexed(100, 101));
      assertThrows(IllegalArgumentException.class, () -> writer.beginIndexed(CAPACITY + 1, 1));
      assertThrows(IllegalArgumentException.class, () -> writer.beginBitmask(-1));
      chunk.close();
    }
  }

  /**
   * Change 124.9 "Trusted publication": a generated loop's positions are installed without the
   * per-position pass and equal the validated publication; the checked lifetime mode validates.
   */
  @Test
  void trustedPublicationEqualsValidatedAndIsCheckedInTheCheckedMode() {
    int[] survivors = {0, 7, 63, 64, 99};
    for (boolean validated : new boolean[] {true, false}) {
      try (MemoryScope scope = MemoryScope.create("trusted", ScopeRole.WORKER)) {
        DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
        chunk.reset(100);
        SelectionWriter writer = chunk.selectionWriter();
        MemorySegment positions = writer.beginIndexed(100, 100);
        for (int i = 0; i < survivors.length; i++) {
          positions.set(NativeLayouts.LE_INT, (long) i << 2, survivors[i]);
        }
        if (validated) {
          writer.publishIndexed(survivors.length);
        } else {
          writer.publishTrusted(survivors.length);
        }
        assertArrayEquals(survivors, positions(chunk.state().selection()));
        assertEquals(survivors.length, chunk.rowCount());
        chunk.close();
      }
    }
    try (MemoryScope scope = MemoryScope.create("trusted", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.reset(100);
      SelectionWriter writer = chunk.selectionWriter();
      MemorySegment positions = writer.beginIndexed(100, 10);
      positions.set(NativeLayouts.LE_INT, 0, 5);
      positions.set(NativeLayouts.LE_INT, 4, 3);
      // Outside the checked mode the trusted path does not look at the positions...
      writer.publishTrusted(2);
      assertEquals(2, chunk.state().selection().selectedCount());
      // ...but still rejects a count beyond the begun capacity.
      writer.beginIndexed(100, 10);
      assertThrows(IllegalArgumentException.class, () -> writer.publishTrusted(11));
      chunk.close();
    }
    MemoryGovernor checked =
        new MemoryGovernor(
            Long.MAX_VALUE,
            new MemoryMetrics(),
            io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode.CHECKED_LEASE);
    try (MemoryScope scope = MemoryScope.create("checked", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, checked, scope);
      chunk.reset(100);
      SelectionVector installed = chunk.state().selection();
      SelectionWriter writer = chunk.selectionWriter();
      MemorySegment positions = writer.beginIndexed(100, 10);
      positions.set(NativeLayouts.LE_INT, 0, 5);
      positions.set(NativeLayouts.LE_INT, 4, 3);
      assertThrows(IllegalArgumentException.class, () -> writer.publishTrusted(2));
      assertSame(installed, chunk.state().selection());
      chunk.close();
    }
  }

  @Test
  void bitmaskPublicationClearsBitsBeyondTheDomain() {
    try (MemoryScope scope = MemoryScope.create("tail", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.reset(100);
      SelectionWriter writer = chunk.selectionWriter();
      MemorySegment words = writer.beginBitmask(100);
      // Whole-word stores without tail masking, including bits past row 99.
      words.set(NativeLayouts.LE_LONG, 0, -1L);
      words.set(NativeLayouts.LE_LONG, 8, -1L);
      writer.publishBitmask();
      SelectionVector published = chunk.state().selection();
      assertEquals(100, published.selectedCount());
      MemorySegment read = published.bitmaskWords();
      assertEquals(-1L, read.get(NativeLayouts.LE_LONG, 0));
      assertEquals((1L << 36) - 1, read.get(NativeLayouts.LE_LONG, 8));
      for (long offset = 16; offset + 8 <= read.byteSize(); offset += 8) {
        assertEquals(0L, read.get(NativeLayouts.LE_LONG, offset), "no stale bits past the domain");
      }
      assertArrayEquals(IntStream.range(0, 100).toArray(), positions(published));
      chunk.close();
    }
  }

  @Test
  void emptyAndFullSelections() {
    try (MemoryScope scope = MemoryScope.create("edges", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.reset(CAPACITY);
      SelectionWriter writer = chunk.selectionWriter();
      writer.beginIndexed(CAPACITY, 0);
      writer.publishIndexed(0);
      assertEquals(0, chunk.state().selection().selectedCount());
      assertEquals(0, chunk.rowCount());
      writer.beginBitmask(0);
      writer.publishBitmask();
      assertEquals(0, chunk.state().selection().selectedCount());
      MemorySegment positions = writer.beginIndexed(CAPACITY, CAPACITY);
      for (int i = 0; i < CAPACITY; i++) {
        positions.set(NativeLayouts.LE_INT, (long) i << 2, i);
      }
      writer.publishIndexed(CAPACITY);
      assertArrayEquals(
          IntStream.range(0, CAPACITY).toArray(), positions(chunk.state().selection()));
      chunk.validateForPublication();
      chunk.close();
    }
  }

  @Test
  void readSegmentsAreReadOnlyAndSupportMaskedVectorLoads() {
    try (MemoryScope scope = MemoryScope.create("segments", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.reset(CAPACITY);
      SelectionWriter writer = chunk.selectionWriter();
      MemorySegment positions = writer.beginIndexed(CAPACITY, 3);
      positions.set(NativeLayouts.LE_INT, 0, 3);
      positions.set(NativeLayouts.LE_INT, 4, 70);
      positions.set(NativeLayouts.LE_INT, 8, 199);
      writer.publishIndexed(3);
      MemorySegment read = chunk.state().selection().positionsSegment();
      assertTrue(read.isReadOnly());
      assertEquals(70, read.get(NativeLayouts.LE_INT, 4));
      assertThrows(RuntimeException.class, () -> read.set(NativeLayouts.LE_INT, 0, 1));
      assertThrows(IllegalStateException.class, () -> chunk.state().selection().bitmaskWords());

      MemorySegment words = writer.beginBitmask(CAPACITY);
      for (int row = 0; row < CAPACITY; row += 7) {
        long offset = (long) (row >>> 6) << 3;
        words.set(
            NativeLayouts.LE_LONG,
            offset,
            words.get(NativeLayouts.LE_LONG, offset) | 1L << (row & 63));
      }
      writer.publishBitmask();
      SelectionVector bitmask = chunk.state().selection();
      MemorySegment bits = bitmask.bitmaskWords();
      assertTrue(bits.isReadOnly());
      assertThrows(RuntimeException.class, () -> bits.set(NativeLayouts.LE_LONG, 0, 0L));
      assertThrows(IllegalStateException.class, bitmask::positionsSegment);
      VectorSpecies<Long> species = LongVector.SPECIES_PREFERRED;
      int domainWords = (CAPACITY + 63) >>> 6;
      long popcount = 0;
      for (int word = 0; word < domainWords; word += species.length()) {
        VectorMask<Long> inRange = species.indexInRange(word, domainWords);
        LongVector block =
            LongVector.fromMemorySegment(
                species, bits, (long) word << 3, ByteOrder.LITTLE_ENDIAN, inRange);
        for (int lane = 0; lane < species.length(); lane++) {
          popcount += Long.bitCount(block.lane(lane));
        }
      }
      assertEquals(bitmask.selectedCount(), popcount);
      assertEquals((CAPACITY + 6) / 7, popcount);
      chunk.close();
    }
  }

  @Test
  void publicationRecordsTheWritersRowDomain() {
    try (MemoryScope scope = MemoryScope.create("domain", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.reset(CAPACITY);
      assertEquals(CAPACITY, chunk.state().selection().domainCount());
      SelectionWriter writer = chunk.selectionWriter();

      MemorySegment positions = writer.beginIndexed(70, 2);
      positions.set(NativeLayouts.LE_INT, 0, 5);
      positions.set(NativeLayouts.LE_INT, 4, 69);
      writer.publishIndexed(2);
      assertEquals(70, chunk.state().selection().domainCount());

      MemorySegment words = writer.beginBitmask(130);
      words.set(NativeLayouts.LE_LONG, 16, 1L);
      writer.publishBitmask();
      SelectionVector bitmask = chunk.state().selection();
      assertEquals(130, bitmask.domainCount());
      // Cursor iteration and its word count follow the published domain.
      assertArrayEquals(new int[] {128}, positions(bitmask));

      // The scratch operations restore the full capacity domain on the swapped scratches.
      chunk.reset(CAPACITY);
      assertEquals(CAPACITY, chunk.state().selection().domainCount());
      chunk.setFlatSingleValue(CAPACITY - 1);
      assertEquals(CAPACITY, chunk.state().selection().domainCount());
      chunk.reset(CAPACITY);
      writer.beginBitmask(CAPACITY);
      writer.publishBitmask();
      assertEquals(CAPACITY, chunk.state().selection().domainCount());
      chunk.close();
    }
  }

  @Test
  void stateOwnedScratchCannotBeShrunkThroughThePublicReset() {
    try (MemoryScope scope = MemoryScope.create("scratch-reset", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.reset(CAPACITY);
      SelectionVector scratch = chunk.state().selection();
      assertThrows(IllegalStateException.class, () -> scratch.reset(5));
      SelectionWriter writer = chunk.selectionWriter();
      MemorySegment positions = writer.beginIndexed(CAPACITY, 1);
      positions.set(NativeLayouts.LE_INT, 0, CAPACITY - 1);
      writer.publishIndexed(1);
      SelectionVector written = chunk.state().selection();
      assertThrows(IllegalStateException.class, () -> written.reset(5));
      assertArrayEquals(new int[] {CAPACITY - 1}, positions(written));
      assertEquals(CAPACITY, written.domainCount());
      chunk.close();
    }
  }

  @Test
  void returnedPoolBorrowsCannotWrite() {
    try (MemoryScope scope = MemoryScope.create("pool", ScopeRole.QUERY);
        DataChunkPool pool = DataChunkPool.create("writer", 1, CAPACITY, governor, scope)) {
      PooledBatch batch = pool.acquire(List.of(VectorLayout.fixedWidth(4, false)));
      DataChunk chunk = batch.chunk();
      chunk.selectionWriter();
      batch.close();
      assertThrows(IllegalStateException.class, chunk::selectionWriter);
    }
  }

  private SelectionVector install(
      DataChunk chunk, SelectionForm form, int[] positions, MemoryScope scope) {
    chunk.reset(150);
    switch (form) {
      case ALL -> {
        return null;
      }
      case INDEXED -> {
        SelectionVector caller = SelectionVector.indexed(positions, CAPACITY, governor, scope);
        chunk.setSelection(caller);
        chunk.setCount(positions.length);
        return caller;
      }
      case BITMASK -> {
        long[] words = new long[(CAPACITY + 63) >>> 6];
        for (int position : positions) {
          words[position >>> 6] |= 1L << (position & 63);
        }
        SelectionVector caller =
            SelectionVector.bitmask(words, positions.length, CAPACITY, governor, scope);
        chunk.setSelection(caller);
        chunk.setCount(positions.length);
        return caller;
      }
    }
    throw new AssertionError();
  }

  /** A filter keeping even positions, reading the current selection while writing the next. */
  private static void refineEven(DataChunk chunk, SelectionForm target, int rowDomain) {
    SelectionVector current = chunk.state().selection();
    SelectionCursor cursor = new SelectionCursor();
    cursor.reset(current);
    SelectionWriter writer = chunk.selectionWriter();
    if (target == SelectionForm.INDEXED) {
      MemorySegment out = writer.beginIndexed(rowDomain, (int) current.selectedCount());
      int written = 0;
      for (int row = cursor.next(); row >= 0; row = cursor.next()) {
        if ((row & 1) == 0) {
          out.set(NativeLayouts.LE_INT, (long) written++ << 2, row);
        }
      }
      writer.publishIndexed(written);
    } else {
      MemorySegment out = writer.beginBitmask(rowDomain);
      for (int row = cursor.next(); row >= 0; row = cursor.next()) {
        if ((row & 1) == 0) {
          long offset = (long) (row >>> 6) << 3;
          out.set(
              NativeLayouts.LE_LONG,
              offset,
              out.get(NativeLayouts.LE_LONG, offset) | 1L << (row & 63));
        }
      }
      writer.publishBitmask();
    }
  }

  static int[] positions(SelectionVector selection) {
    int[] out = new int[(int) selection.selectedCount()];
    SelectionCursor cursor = new SelectionCursor();
    cursor.reset(selection);
    int i = 0;
    for (int row = cursor.next(); row >= 0; row = cursor.next()) {
      out[i++] = row;
    }
    assertEquals(out.length, i);
    return out;
  }
}
