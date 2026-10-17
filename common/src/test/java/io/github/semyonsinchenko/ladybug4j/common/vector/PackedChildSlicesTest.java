package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.lang.foreign.MemorySegment;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/**
 * Packed parent/child slices: ordered slice recovery including zero-child parents, the
 * first-zero/monotonic/terminal invariants, rejection before any allocation, the owned off-heap
 * prefix buffer, and the synchronous-batch parent lifetime.
 */
class PackedChildSlicesTest {

  @Test
  void multipleParentsWithZeroChildParentsRecoverOrderedSlices() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      SelectionVector parents = SelectionVector.indexed(new int[] {1, 4, 7}, 8, governor, scope);
      // Three selected parents producing 2, 0, and 1 children: the terminal entry binds to the
      // selected child count (3), which the descriptor validates against the terminal entry.
      PackedChildSlices slices =
          PackedChildSlices.validate(parents, new long[] {0L, 2L, 2L, 3L}, 3, governor, scope);
      // The retained parent selection is the descriptor's own authority, not the caller's
      // reference; it reports the same validated selection.
      assertNotSame(parents, slices.parentSelection());
      assertEquals(3, slices.parentSelection().selectedCount());
      assertEquals(3, slices.parentCount());
      assertEquals(0L, slices.parentChildStart(0));
      assertEquals(2L, slices.parentChildCount(0));
      assertEquals(2L, slices.parentChildStart(1));
      assertEquals(0L, slices.parentChildCount(1));
      assertEquals(2L, slices.parentChildStart(2));
      assertEquals(1L, slices.parentChildCount(2));
      assertEquals(3L, slices.childCount());
      // The descriptor owns an off-heap prefix buffer with the exact validated content.
      MemorySegment offsets = slices.prefixOffsets();
      assertTrue(offsets.isNative(), "the prefix buffer must be off-heap");
      assertEquals(0L, offsets.getAtIndex(LeLayouts.LONG, 0));
      assertEquals(2L, offsets.getAtIndex(LeLayouts.LONG, 1));
      assertEquals(2L, offsets.getAtIndex(LeLayouts.LONG, 2));
      assertEquals(3L, offsets.getAtIndex(LeLayouts.LONG, 3));
      slices.close();
      parents.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void deniedOffsetAllocationLeavesNoSnapshotAuthority() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      // The limit admits the parent selection (3 int32 positions round to 16 bytes) but not the
      // offset buffer (4 int64 entries round to 32 bytes), so the owner allocation inside
      // validate() is denied after validation.
      MemoryGovernor governor = new MemoryGovernor(20, new MemoryMetrics());
      SelectionVector parents = SelectionVector.indexed(new int[] {0, 2, 4}, 8, governor, scope);
      try {
        assertThrows(
            IllegalStateException.class,
            () ->
                PackedChildSlices.validate(
                    parents, new long[] {0L, 1L, 2L, 3L}, 3, governor, scope));
        // The failed validate released its snapshot retain: closing the parent selection releases
        // every byte, and the scope close below is quiet instead of reporting a leaked lease.
        parents.close();
        assertEquals(0, governor.metrics().snapshot().currentBytes());
      } finally {
        scope.close();
      }
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void emptyParentSelectionAcceptsAnAllEmptyPrefix() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      // An empty parent selection selects nothing; the single zero terminal entry is valid.
      SelectionVector parent = SelectionVector.all(0, 0);
      PackedChildSlices slices =
          PackedChildSlices.validate(parent, new long[] {0L}, 0, governor, scope);
      assertEquals(0, slices.parentCount());
      assertEquals(0L, slices.childCount());
      slices.close();
      parent.close();
    }
  }

  @Test
  void invariantsAreRejectedBeforeAnyAllocation() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      SelectionVector parents = SelectionVector.all(0, 3);
      long baseline = allocator.getAllocatedMemory();

      assertThrows(
          IllegalArgumentException.class,
          () -> PackedChildSlices.validate(null, new long[4], 3, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () -> PackedChildSlices.validate(parents, null, 3, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () -> PackedChildSlices.validate(parents, new long[] {0L, 1L}, -1, governor, scope));

      // The entry count must match the parent selection's selected count (three selected parents
      // need four entries; two entries declare one parent).
      assertThrows(
          IllegalArgumentException.class,
          () -> PackedChildSlices.validate(parents, new long[] {0L, 1L, 2L}, 2, governor, scope));

      // The first offset must be zero.
      assertThrows(
          IllegalArgumentException.class,
          () ->
              PackedChildSlices.validate(parents, new long[] {1L, 2L, 3L, 4L}, 3, governor, scope));
      // Offsets must be monotonic non-decreasing.
      assertThrows(
          IllegalArgumentException.class,
          () ->
              PackedChildSlices.validate(parents, new long[] {0L, 2L, 1L, 3L}, 3, governor, scope));
      // The terminal entry must equal the declared child count.
      assertThrows(
          IllegalArgumentException.class,
          () ->
              PackedChildSlices.validate(parents, new long[] {0L, 1L, 2L, 5L}, 3, governor, scope));

      // A closed parent selection is rejected before any descriptor exists.
      SelectionVector closed = SelectionVector.all(0, 2);
      closed.close();
      assertThrows(
          IllegalArgumentException.class,
          () -> PackedChildSlices.validate(closed, new long[] {0L, 1L, 2L}, 2, governor, scope));
      // Every rejected request allocated nothing.
      assertEquals(baseline, allocator.getAllocatedMemory());
      parents.close();
    }
  }

  @Test
  void retainedParentSelectionOutlivesTheCallerReferenceAndCloseIsDeterministic() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      SelectionVector parents = SelectionVector.indexed(new int[] {0, 1}, 2, governor, scope);
      PackedChildSlices slices =
          PackedChildSlices.validate(parents, new long[] {0L, 1L, 2L}, 2, governor, scope);
      // The descriptor retains the parent-selection authority for the batch: closing the caller's
      // reference does not invalidate the packed reads.
      parents.close();
      assertEquals(0L, slices.parentChildStart(0));
      assertEquals(1L, slices.parentChildCount(0));
      assertEquals(1L, slices.parentChildStart(1));
      assertEquals(1L, slices.parentChildCount(1));
      assertEquals(2L, slices.childCount());
      // Closing the descriptor releases the retained authority with it.
      slices.close();
      assertThrows(IllegalStateException.class, () -> slices.parentChildStart(0));
      assertThrows(IllegalStateException.class, () -> slices.parentChildCount(0));
      assertThrows(IllegalStateException.class, slices::childCount);
      assertThrows(IllegalStateException.class, slices::parentSelection);
      slices.close();
    }
  }

  @Test
  void closeReleasesTheOwnedPrefixBufferExactlyOnce() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      SelectionVector parents = SelectionVector.indexed(new int[] {0, 1}, 2, governor, scope);
      PackedChildSlices slices =
          PackedChildSlices.validate(parents, new long[] {0L, 1L, 2L}, 2, governor, scope);
      assertTrue(governor.metrics().snapshot().currentBytes() > 0, "the prefix buffer is live");
      slices.close();
      // The descriptor's prefix buffer is released; the parent selection's own metadata remains.
      assertEquals(8, governor.metrics().snapshot().currentBytes());
      slices.close();
      assertEquals(8, governor.metrics().snapshot().currentBytes());
      parents.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void consistencyCheckRejectsStaleSlices() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      SelectionVector parents = SelectionVector.indexed(new int[] {0, 1}, 2, governor, scope);
      PackedChildSlices slices =
          PackedChildSlices.validate(parents, new long[] {0L, 1L, 2L}, 2, governor, scope);
      slices.validateConsistency(parents);

      SelectionVector other = SelectionVector.all(0, 2);
      assertThrows(IllegalStateException.class, () -> slices.validateConsistency(other));
      other.close();

      // Offsets rewritten behind the descriptor's back fail the re-check at publication.
      slices.prefixOffsets().setAtIndex(LeLayouts.LONG, 2, 5L);
      assertThrows(IllegalStateException.class, () -> slices.validateConsistency(parents));
      slices.close();
      parents.close();
    }
  }

  @Test
  void parentSelectionRemorphAfterValidationIsRejectedAtPublication() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      // The realistic hazard: the parent is the chunk state's reusable scratch, which in-place
      // operations re-morph. The descriptor's snapshot shares the scratch's buffer, so only the
      // pinned form, count, and first position can detect a silent content change.
      DataChunkState state = DataChunkState.create(8, governor, scope);
      state.setFlatSingleValue(2);
      SelectionVector parent = state.selection();
      PackedChildSlices slices =
          PackedChildSlices.validate(parent, new long[] {0L, 1L}, 1L, governor, scope);
      state.setPackedSlices(slices);
      state.setSelection(parent);
      state.setCount(1);
      state.validateForPublication();

      // Re-morph the same scratch instance: same object, same form and count, different content.
      state.setFlatSingleValue(4);
      IllegalStateException stale =
          assertThrows(IllegalStateException.class, state::validateForPublication);
      assertTrue(stale.getMessage().contains("changed after the packed child slices"));

      // A count change is rejected as well.
      state.setFlatSingleValue(2);
      parent.declareRowCount(0);
      assertThrows(IllegalStateException.class, state::validateForPublication);
      state.close();
    }
  }
}
