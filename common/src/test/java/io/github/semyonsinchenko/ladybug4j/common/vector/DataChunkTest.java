package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/**
 * The closeable one-domain vector container: shared exact state and capacity on insert, ordered
 * slots, publication validation, deterministic close, and reset for reuse across alternating
 * batches with no stale state.
 */
class DataChunkTest {

  @Test
  void insertsShareTheExactStateCapacityAndOrderedSlots() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunk chunk = DataChunk.create(8, governor, scope);
      assertEquals(1L, chunk.generation());
      assertEquals(8, chunk.capacity());
      assertEquals(0, chunk.vectorSlots());
      assertEquals(0, chunk.filledSlots());
      assertEquals(0, chunk.rowCount());

      ValueVector first =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, false), 8, chunk.state(), governor, scope);
      ValueVector second =
          ValueVector.allocate(VectorLayout.utf8(true), 8, chunk.state(), governor, scope);
      chunk.setVector(1, second);
      chunk.setVector(0, first);
      assertEquals(2, chunk.vectorSlots());
      assertEquals(2, chunk.filledSlots());
      assertSame(first, chunk.vector(0));
      assertSame(second, chunk.vector(1));
      assertSame(first, chunk.vectors().get(0));
      assertSame(second, chunk.vectors().get(1));
      assertSame(chunk.state(), first.state());
      assertSame(chunk.state(), second.state());

      // Ordered positional inserts allow sparse prefixes; publication rejects the hole.
      ValueVector filler =
          ValueVector.allocate(
              VectorLayout.fixedWidth(4, false), 8, chunk.state(), governor, scope);
      chunk.setVector(3, filler);
      assertNull(chunk.vector(2));
      assertEquals(4, chunk.vectorSlots());
      assertEquals(3, chunk.filledSlots());
      chunk.state().setCount(8);
      assertThrows(IllegalStateException.class, chunk::validateForPublication);
      chunk.state().setCount(0);

      // vectors() exposes the same holes as vector(): a null unfilled interior slot is listed,
      // and the returned view is unmodifiable. List.copyOf would throw on the null element.
      List<ValueVector> listed = chunk.vectors();
      assertEquals(4, listed.size());
      assertNull(listed.get(2));
      assertSame(filler, listed.get(3));
      assertThrows(UnsupportedOperationException.class, () -> listed.add(null));

      chunk.state().setCount(0);
      chunk.close();
    }
  }

  @Test
  void insertsRejectMismatchedStateCapacityAndSlots() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunk chunk = DataChunk.create(8, governor, scope);
      DataChunk other = DataChunk.create(8, governor, scope);

      ValueVector matching =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, false), 8, chunk.state(), governor, scope);
      chunk.setVector(0, matching);

      // A vector whose capacity differs from its own state can never be built, so the chunk
      // capacity invariant is enforced at allocation time first.
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.allocate(
                  VectorLayout.fixedWidth(8, false), 4, other.state(), governor, scope));
      ValueVector foreign =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, false), 8, other.state(), governor, scope);
      assertThrows(IllegalArgumentException.class, () -> chunk.setVector(1, foreign));
      assertThrows(IllegalArgumentException.class, () -> chunk.setVector(0, matching));
      ValueVector duplicateInstance =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, false), 8, chunk.state(), governor, scope);
      chunk.setVector(2, duplicateInstance);
      assertThrows(IllegalArgumentException.class, () -> chunk.setVector(3, matching));
      assertThrows(IllegalArgumentException.class, () -> chunk.setVector(4, null));
      assertThrows(IllegalArgumentException.class, () -> chunk.setVector(-1, matching));

      matching.close();
      foreign.close();
      duplicateInstance.close();
      chunk.close();
      other.close();
      // Closed chunks reject inserts deterministically.
      assertThrows(IllegalStateException.class, () -> other.setVector(0, matching));
    }
  }

  @Test
  void closeIsIdempotentAndReleasesTheStateSelection() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunk chunk = DataChunk.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), 8, chunk.state(), governor, scope);
      vector.setLong(0, 42L);
      chunk.setVector(0, vector);
      chunk.state().setCount(8);
      long ownedBytes = governor.metrics().snapshot().currentBytes();
      assertTrue(ownedBytes > 0);

      chunk.close();
      chunk.close();
      // Every vector lease closed once with the chunk; the buffers themselves stay scope-owned.
      assertThrows(IllegalStateException.class, () -> vector.getLong(0));
      assertThrows(IllegalStateException.class, () -> chunk.state().selection().selectedCount());
      assertThrows(IllegalStateException.class, () -> chunk.reset(0));
      assertEquals(ownedBytes, governor.metrics().snapshot().currentBytes());
      scope.close();
      // The scope release closes the chunk-created owners; native bytes return to the baseline.
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void resetAlternatingBatchesObserveNoStaleState() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunk chunk = DataChunk.create(16, governor, scope);
      ValueVector numbers =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, true), 16, chunk.state(), governor, scope);
      ValueVector names =
          ValueVector.allocate(VectorLayout.utf8(true), 16, chunk.state(), governor, scope);
      chunk.setVector(0, numbers);
      chunk.setVector(1, names);

      // Batch one: nulls, UTF-8 values, the flat single-value state, and packed slices.
      for (int i = 0; i < 16; i++) {
        numbers.setLong(i, 100L + i);
      }
      numbers.setNull(3);
      names.appendUtf8(0, "hello".getBytes());
      chunk.state().setFlatSingleValue(1);
      chunk
          .state()
          .setPackedSlices(
              PackedChildSlices.validate(
                  new int[] {1}, new long[] {0L, 1L}, 1, chunk.capacity(), governor, scope));
      // The flat batch publishes its single selected parent.
      chunk.state().setCount(1);
      chunk.validateForPublication();
      assertEquals(DataChunkState.DomainState.FLAT, chunk.state().domainState());

      // Reset to a five-row unflat domain: everything batch-local is restored.
      chunk.reset(5);
      assertEquals(5, chunk.rowCount());
      assertEquals(DataChunkState.DomainState.UNFLAT, chunk.state().domainState());
      assertNull(chunk.state().packedSlices());
      assertEquals(SelectionForm.ALL, chunk.state().selection().form());
      assertEquals(0, chunk.state().selection().start());
      assertEquals(5, chunk.state().selection().count());
      for (int i = 0; i < 5; i++) {
        assertFalse(numbers.isNull(i));
        assertFalse(names.isNull(i));
      }
      // Validity publication tails above the exposed count are zero.
      MemorySegment validity = numbers.validityData();
      assertEquals(0x1F, validity.get(ValueLayout.JAVA_BYTE, 0) & 0xFF);
      assertEquals(0, validity.get(ValueLayout.JAVA_BYTE, 1) & 0xFF);
      // The UTF-8 cursor restarts at offset zero: stale bytes and offsets are unreachable.
      names.appendUtf8(0, "X".getBytes());
      assertEquals(1, names.utf8Length(0));
      chunk.validateForPublication();

      // Batch two: empty domain.
      chunk.reset(0);
      assertEquals(0, chunk.rowCount());
      assertEquals(0, chunk.state().selection().selectedCount());
      chunk.validateForPublication();

      // Batch three: a fresh filtered selection over the restored full domain.
      chunk.reset(16);
      assertEquals(16, chunk.rowCount());
      SelectionVector filtered = SelectionVector.indexed(new int[] {2, 9}, 16, governor, scope);
      chunk.state().setSelection(filtered);
      chunk.state().setCount(2);
      chunk.validateForPublication();
      assertEquals(2, chunk.state().selection().selectedCount());
      filtered.close();
      chunk.close();
    }
  }

  @Test
  void resetRejectsOutOfRangeRowCounts() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunk chunk = DataChunk.create(4, governor, scope);
      assertThrows(IllegalArgumentException.class, () -> chunk.reset(-1));
      assertThrows(IllegalArgumentException.class, () -> chunk.reset(5));
      chunk.reset(4);
      assertEquals(4, chunk.rowCount());
      chunk.close();
    }
  }

  @Test
  void chunkExposesTheSingleHierarchyWithoutAdapters() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunk chunk = DataChunk.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(
              VectorLayout.fixedWidth(4, false), 4, chunk.state(), governor, scope);
      chunk.setVector(0, vector);
      // The container hands out the exact common.vector hierarchy instances: no wrapper types.
      assertSame(vector, chunk.vectors().get(0));
      assertEquals(
          "io.github.semyonsinchenko.ladybug4j.common.vector", DataChunk.class.getPackageName());
      vector.close();
      chunk.close();
    }
  }
}
