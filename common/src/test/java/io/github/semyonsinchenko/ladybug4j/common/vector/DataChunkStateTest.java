package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/** Skeleton behavior of the shared batch state; the chunk stage completes packed slices. */
class DataChunkStateTest {

  @Test
  void createOwnsOneAllSelectionOverTheCapacity() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(16, governor, scope);
      assertEquals(16, state.capacity());
      assertEquals(0, state.count());
      assertEquals(DataChunkState.DomainState.UNFLAT, state.domainState());
      SelectionVector selection = state.selection();
      assertEquals(SelectionForm.ALL, selection.form());
      assertEquals(0, selection.start());
      // The fresh state matches the pinned native freshly-constructed state: an empty unfiltered
      // domain over the declared capacity; producers declare rows before publication.
      assertEquals(0, selection.count());
      assertEquals(16, selection.domainCount());
      // The state hands out its exact shared selection instance.
      assertSame(selection, state.selection());
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void countStaysInsideTheCapacity() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      state.setCount(4);
      assertEquals(4, state.count());
      assertThrows(IllegalArgumentException.class, () -> state.setCount(-1));
      assertThrows(IllegalArgumentException.class, () -> state.setCount(5));
    }
  }

  @Test
  void selectionReplacementSharesTheNewInstanceAndRejectsClosedSelections() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      SelectionVector replacement = SelectionVector.all(1, 3);
      state.setSelection(replacement);
      assertSame(replacement, state.selection());
      replacement.close();
      assertThrows(IllegalStateException.class, () -> state.setSelection(replacement));
    }
  }

  @Test
  void selectionsBeyondTheBatchDomainAreRejected() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(8, governor, scope);
      // A selection over rows outside the batch capacity can never be installed, let alone
      // published.
      assertThrows(
          IllegalArgumentException.class, () -> state.setSelection(SelectionVector.all(100, 1)));
      assertThrows(
          IllegalArgumentException.class, () -> state.setSelection(SelectionVector.all(0, 9)));
      // An allocated selection whose domain exceeds the batch capacity is rejected and stays the
      // caller's responsibility to close.
      SelectionVector oversized = SelectionVector.indexed(new int[] {2, 8}, 16, governor, scope);
      try {
        assertThrows(IllegalArgumentException.class, () -> state.setSelection(oversized));
      } finally {
        oversized.close();
      }
      state.setSelection(SelectionVector.all(0, 8));
      state.setCount(8);
      state.validateForPublication();
    }
  }

  @Test
  void domainStateIsStoredAndValidatedAtPublication() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      assertThrows(IllegalArgumentException.class, () -> state.setDomainState(null));

      // A populated flat state must select exactly one position with a count of zero or one.
      state.setDomainState(DataChunkState.DomainState.FLAT);
      state.setCount(2);
      assertThrows(IllegalStateException.class, state::validateForPublication);
      state.setCount(0);
      assertThrows(IllegalStateException.class, state::validateForPublication);
      SelectionVector flat = SelectionVector.all(2, 1);
      state.setSelection(flat);
      state.setCount(1);
      state.validateForPublication();
      flat.close();

      // Unflat states accept zero through capacity selected positions, with count == selected.
      state.setDomainState(DataChunkState.DomainState.UNFLAT);
      SelectionVector indexed = SelectionVector.indexed(new int[] {0, 3}, 4, governor, scope);
      state.setSelection(indexed);
      assertThrows(IllegalStateException.class, state::validateForPublication);
      state.setCount(2);
      state.validateForPublication();
      indexed.close();
    }
  }

  @Test
  void flatSingleValueStateSelectsExactlyOnePosition() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(8, governor, scope);
      state.setCount(1);
      state.setFlatSingleValue(5);
      assertEquals(DataChunkState.DomainState.FLAT, state.domainState());
      // The row-domain count is unchanged; the selection is the single indexed position.
      assertEquals(1, state.count());
      assertEquals(SelectionForm.INDEXED, state.selection().form());
      assertEquals(1, state.selection().selectedCount());
      assertEquals(5, state.selection().positionAt(0));
      state.validateForPublication();
      state.selection().close();

      // Uninitialized positions are valid single values too.
      DataChunkState fresh = DataChunkState.create(8, governor, scope);
      fresh.setFlatSingleValue(0);
      assertEquals(0, fresh.count());
      fresh.validateForPublication();
      fresh.selection().close();
    }
  }

  @Test
  void unflatStateKeepsTheSelectionAndAcceptsZeroThroughCapacity() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      SelectionVector indexed = SelectionVector.indexed(new int[] {1, 2}, 4, governor, scope);
      state.setSelection(indexed);
      state.setFlatSingleValue(0);
      assertEquals(DataChunkState.DomainState.FLAT, state.domainState());

      state.setUnflat();
      assertEquals(DataChunkState.DomainState.UNFLAT, state.domainState());
      // setUnflat keeps the selection installed at the time of the call.
      assertEquals(SelectionForm.INDEXED, state.selection().form());
      state.setCount(1);
      state.validateForPublication();

      // Every selected size from zero through capacity publishes as unflat.
      SelectionVector empty = SelectionVector.all(0, 0);
      state.setSelection(empty);
      state.setCount(0);
      state.validateForPublication();
      SelectionVector full = SelectionVector.all(0, 4);
      state.setSelection(full);
      state.setCount(4);
      state.validateForPublication();
      empty.close();
      full.close();
      indexed.close();
      // The state closes its own scratch selection (allocated by setFlatSingleValue); the
      // caller-installed selections above were closed explicitly.
      state.close();
    }
  }

  @Test
  void invalidTransitionsPublishNoPartialState() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      SelectionVector before = state.selection();
      assertThrows(IllegalArgumentException.class, () -> state.setFlatSingleValue(-1));
      assertThrows(IllegalArgumentException.class, () -> state.setFlatSingleValue(4));
      // The rejected transitions changed nothing: same selection, still the default unflat state.
      assertSame(before, state.selection());
      assertEquals(SelectionForm.ALL, state.selection().form());
      assertEquals(DataChunkState.DomainState.UNFLAT, state.domainState());
      assertThrows(IllegalArgumentException.class, () -> state.setPackedSlices(null));
      state.validateForPublication();
    }
  }

  @Test
  void packedSlicesArePublicationCheckedIndependentlyOfTheLiveSelection() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(8, governor, scope);
      PackedChildSlices slices =
          PackedChildSlices.validate(
              new int[] {1, 4}, new long[] {0L, 1L, 2L}, 2, 8, governor, scope);
      SelectionVector initial = SelectionVector.all(0, 2);
      state.setSelection(initial);
      state.setPackedSlices(slices);
      state.setCount(2);
      state.validateForPublication();

      // The packed descriptor is independent of the live selection: a different selection with the
      // same published count does not invalidate the ordered parent positions.
      SelectionVector other = SelectionVector.indexed(new int[] {2, 3}, 8, governor, scope);
      state.setSelection(other);
      state.validateForPublication();
      other.close();

      // The terminal child count is bound to the published child count.
      SelectionVector one = SelectionVector.all(0, 1);
      state.setSelection(one);
      state.setCount(1);
      IllegalStateException stale =
          assertThrows(IllegalStateException.class, state::validateForPublication);
      assertTrue(stale.getMessage().contains("children but the output publishes"));
      state.close();
      one.close();
      initial.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void reinstallingTheStatesOwnPackedDescriptorIsRejected() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(8, governor, scope);
      state.setPackedSlices(
          PackedChildSlices.validate(
              new int[] {0, 3}, new long[] {0L, 1L, 2L}, 2, 8, governor, scope));
      PackedChildSlices own = state.packedSlices();
      // After a batch reset the state's descriptor holds the previous batch's content; installing
      // it again would publish stale slices without validation.
      state.resetForBatch(2);
      IllegalArgumentException rejected =
          assertThrows(IllegalArgumentException.class, () -> state.setPackedSlices(own));
      assertTrue(rejected.getMessage().contains("packedSliceWriter"));
      assertNull(state.packedSlices());
      // The rejected call neither closed nor uninstalled-and-freed the reusable descriptor.
      assertEquals(2, own.parentCount());
      state.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void invalidCapacityAndMissingRuntimeAreRejected() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
    assertThrows(IllegalArgumentException.class, () -> DataChunkState.create(0, governor, scope));
    assertThrows(
        IllegalArgumentException.class,
        () -> DataChunkState.create(1_000_000_001, governor, scope));
    assertThrows(IllegalArgumentException.class, () -> DataChunkState.create(4, null, scope));
    assertThrows(IllegalArgumentException.class, () -> DataChunkState.create(4, governor, null));
    scope.close();
  }

  @Test
  void convertedScratchSurvivesFlatReuse() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(16, governor, scope);
      state.resetForBatch(16);
      SelectionVector scratch = state.selection();
      SelectionVector source = SelectionVector.indexed(new int[] {1, 3, 5}, 16, governor, scope);
      source.convertTo(SelectionForm.BITMASK, scratch, governor.metrics());
      source.close();
      state.setSelection(scratch);
      // The conversion parked a two-byte bitmask buffer in the scratch; flat reuse must grow it to
      // one int32 position instead of writing past its bounds.
      assertDoesNotThrow(() -> state.setFlatSingleValue(2));
      state.setCount(1);
      state.validateForPublication();
      assertEquals(1, state.selection().selectedCount());
      assertEquals(SelectionForm.INDEXED, state.selection().form());
      state.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void installedPackedSlicesAreCopiedIntoRetainedStateBuffers() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(8, governor, scope);
      long[] offsets = {0L, 4L, 8L};
      PackedChildSlices first =
          PackedChildSlices.validate(new int[] {0, 1}, offsets, 8, 8, governor, scope);
      state.setPackedSlices(first);
      // Installation copies into the state's buffers and closes the given descriptor at once.
      assertThrows(IllegalStateException.class, first::parentCount);
      PackedChildSlices installed = state.packedSlices();
      long retained = governor.metrics().snapshot().currentBytes();
      PackedChildSlices second =
          PackedChildSlices.validate(new int[] {1, 0}, offsets, 8, 8, governor, scope);
      state.setPackedSlices(second);
      assertThrows(IllegalStateException.class, second::parentCount);
      assertSame(installed, state.packedSlices(), "the state reuses one descriptor");
      assertEquals(1, installed.parentPosition(0));
      assertEquals(retained, governor.metrics().snapshot().currentBytes(), "no growth on reuse");
      state.resetForBatch(0);
      assertNull(state.packedSlices());
      assertEquals(retained, governor.metrics().snapshot().currentBytes(), "buffers are kept");
      state.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }
}
