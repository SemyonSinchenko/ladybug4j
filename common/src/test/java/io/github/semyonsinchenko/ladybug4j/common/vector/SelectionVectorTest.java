package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.util.ArrayList;
import java.util.List;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/** Selection forms, iteration equivalence, validation, reset, and explicit conversions. */
class SelectionVectorTest {

  private static List<Integer> iterate(SelectionVector selection) {
    List<Integer> positions = new ArrayList<>();
    for (int position = selection.nextPosition(0);
        position >= 0;
        position = selection.nextPosition(position + 1)) {
      positions.add(position);
    }
    return positions;
  }

  @Test
  void allFormSupportsNonZeroContiguousStarts() {
    SelectionVector selection = SelectionVector.all(2, 3);
    assertEquals(SelectionForm.ALL, selection.form());
    assertEquals(2, selection.start());
    assertEquals(3, selection.count());
    assertEquals(5, selection.domainCount());
    assertEquals(3, selection.selectedCount());
    assertEquals(2, selection.positionAt(0));
    assertEquals(4, selection.positionAt(2));
    assertThrows(IndexOutOfBoundsException.class, () -> selection.positionAt(3));
    assertThrows(IndexOutOfBoundsException.class, () -> selection.positionAt(-1));
    assertEquals(2, selection.nextPosition(-5));
    assertEquals(2, selection.nextPosition(0));
    assertEquals(3, selection.nextPosition(3));
    assertEquals(-1, selection.nextPosition(5));
    selection.close();
  }

  @Test
  void emptySelectionsAreValidInEveryForm() {
    SelectionVector all = SelectionVector.all(0, 0);
    assertEquals(0, all.selectedCount());
    assertEquals(-1, all.nextPosition(0));
    all.close();
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      SelectionVector indexed = SelectionVector.indexed(new int[0], 8, governor, scope);
      SelectionVector bitmask = SelectionVector.bitmask(new long[0], 0, 8, governor, scope);
      assertEquals(0, indexed.selectedCount());
      assertEquals(0, bitmask.selectedCount());
      assertEquals(-1, indexed.nextPosition(0));
      assertEquals(-1, bitmask.nextPosition(0));
      assertThrows(IndexOutOfBoundsException.class, () -> indexed.positionAt(0));
      indexed.close();
      bitmask.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void indexedPositionsMustBeStrictlyIncreasingAndInsideTheDomain() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      // Duplicate, descending, negative, and out-of-domain positions are rejected before any
      // buffer is allocated or exposed.
      assertThrows(
          IllegalArgumentException.class,
          () -> SelectionVector.indexed(new int[] {3, 3}, 10, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () -> SelectionVector.indexed(new int[] {5, 3}, 10, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () -> SelectionVector.indexed(new int[] {-1}, 10, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () -> SelectionVector.indexed(new int[] {10}, 10, governor, scope));
      assertEquals(0, governor.metrics().snapshot().currentBytes());
      SelectionVector selection = SelectionVector.indexed(new int[] {2, 7, 9}, 10, governor, scope);
      assertEquals(2, selection.positionAt(0));
      assertEquals(7, selection.positionAt(1));
      assertEquals(9, selection.positionAt(2));
      selection.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void bitmaskRejectsTailBitsPopcountMismatchAndOversizedWords() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      // Bit 4 sits at or above the domain count 3.
      assertThrows(
          IllegalArgumentException.class,
          () -> SelectionVector.bitmask(new long[] {0b10000}, 1, 3, governor, scope));
      // Popcount does not match the declared selected count.
      assertThrows(
          IllegalArgumentException.class,
          () -> SelectionVector.bitmask(new long[] {0b101}, 1, 8, governor, scope));
      // More words than the domain requires.
      assertThrows(
          IllegalArgumentException.class,
          () -> SelectionVector.bitmask(new long[] {0, 0}, 0, 8, governor, scope));
      assertEquals(0, governor.metrics().snapshot().currentBytes());
      SelectionVector selection =
          SelectionVector.bitmask(new long[] {0b10000100}, 2, 10, governor, scope);
      assertEquals(2, selection.selectedCount());
      selection.close();
    }
  }

  @Test
  void formsAreEquivalentOnTheSameApplicablePositions() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      List<Integer> expected = List.of(2, 3, 4, 5, 6);
      SelectionVector all = SelectionVector.all(2, 5);
      SelectionVector indexed =
          SelectionVector.indexed(new int[] {2, 3, 4, 5, 6}, 10, governor, scope);
      SelectionVector bitmask =
          SelectionVector.bitmask(
              new long[] {(1L << 2) | (1L << 3) | (1L << 4) | (1L << 5) | (1L << 6)},
              5,
              10,
              governor,
              scope);
      assertEquals(expected, iterate(all));
      assertEquals(expected, iterate(indexed));
      assertEquals(expected, iterate(bitmask));
      assertThrows(IllegalStateException.class, () -> bitmask.positionAt(0));
      all.close();
      indexed.close();
      bitmask.close();
    }
  }

  @Test
  void bitmaskIterationScansAcrossByteBoundaries() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      SelectionVector selection =
          SelectionVector.bitmask(
              new long[] {(1) | (1L << 9) | (1L << 17)}, 3, 20, governor, scope);
      assertEquals(List.of(0, 9, 17), iterate(selection));
      assertEquals(9, selection.nextPosition(1));
      assertEquals(17, selection.nextPosition(10));
      assertEquals(-1, selection.nextPosition(18));
      assertEquals(-1, selection.nextPosition(20));
      selection.close();
    }
  }

  @Test
  void resetReturnsToAllAndMetadataBytesReturnToBaseline() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      SelectionVector selection = SelectionVector.indexed(new int[] {1, 4, 5}, 8, governor, scope);
      // Twelve logical bytes round up to the 16-byte allocation granularity.
      assertEquals(16, governor.metrics().snapshot().currentBytes());
      selection.reset(6);
      assertEquals(SelectionForm.ALL, selection.form());
      assertEquals(0, selection.start());
      assertEquals(6, selection.count());
      assertEquals(6, selection.domainCount());
      assertEquals(6, selection.selectedCount());
      assertEquals(0, governor.metrics().snapshot().currentBytes());
      // A reset selection is reusable scratch for a later conversion.
      MemoryMetrics metrics = governor.metrics();
      SelectionVector source = SelectionVector.indexed(new int[] {2}, 6, governor, scope);
      source.convertTo(selection, metrics);
      assertEquals(SelectionForm.BITMASK, selection.form());
      assertEquals(List.of(2), iterate(selection));
      source.close();
      selection.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void closeIsIdempotentAndAccessAfterCloseFails() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      SelectionVector selection = SelectionVector.bitmask(new long[] {0b1}, 1, 8, governor, scope);
      assertFalse(selection.isClosed());
      selection.close();
      selection.close();
      assertTrue(selection.isClosed());
      assertThrows(IllegalStateException.class, selection::form);
      assertThrows(IllegalStateException.class, () -> selection.nextPosition(0));
      assertThrows(IllegalStateException.class, () -> selection.reset(4));
      SelectionVector all = SelectionVector.all(0, 4);
      all.close();
      assertThrows(IllegalStateException.class, all::selectedCount);
    }
  }

  @Test
  void conversionsFromAllRecordSourceTargetCountAndMetadataBytes() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();

      SelectionVector allSource = SelectionVector.all(0, 8);
      SelectionVector indexedDestination = SelectionVector.uninitialized(8, governor, scope);
      allSource.convertTo(SelectionForm.INDEXED, indexedDestination, metrics);
      assertEquals(SelectionForm.INDEXED, indexedDestination.form());
      assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7), iterate(indexedDestination));
      assertEquals(
          new MemoryMetrics.SelectionConversion(SelectionForm.ALL, SelectionForm.INDEXED, 8, 32),
          metrics.lastSelectionConversion());
      assertEquals(32, metrics.snapshot().selectionConversionMetadataBytes());
      indexedDestination.close();

      SelectionVector bitmaskDestination = SelectionVector.uninitialized(8, governor, scope);
      allSource.convertTo(SelectionForm.BITMASK, bitmaskDestination, metrics);
      assertEquals(SelectionForm.BITMASK, bitmaskDestination.form());
      assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7), iterate(bitmaskDestination));
      assertEquals(
          new MemoryMetrics.SelectionConversion(SelectionForm.ALL, SelectionForm.BITMASK, 8, 1),
          metrics.lastSelectionConversion());
      bitmaskDestination.close();
      allSource.close();
      assertEquals(0, metrics.snapshot().currentBytes());
    }
  }

  @Test
  void indexedAndBitmaskConvertIntoEachOther() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();

      SelectionVector indexed = SelectionVector.indexed(new int[] {1, 3}, 8, governor, scope);
      SelectionVector destination = SelectionVector.uninitialized(8, governor, scope);
      indexed.convertTo(destination, metrics);
      assertEquals(SelectionForm.BITMASK, destination.form());
      assertEquals(List.of(1, 3), iterate(destination));
      assertEquals(
          new MemoryMetrics.SelectionConversion(SelectionForm.INDEXED, SelectionForm.BITMASK, 2, 1),
          metrics.lastSelectionConversion());
      indexed.close();

      SelectionVector back = SelectionVector.uninitialized(8, governor, scope);
      destination.convertTo(back, metrics);
      assertEquals(SelectionForm.INDEXED, back.form());
      assertEquals(List.of(1, 3), iterate(back));
      assertEquals(3, back.positionAt(1));
      assertEquals(
          new MemoryMetrics.SelectionConversion(SelectionForm.BITMASK, SelectionForm.INDEXED, 2, 8),
          metrics.lastSelectionConversion());
      assertEquals(List.of(1, 3), iterate(back));
      destination.close();
      back.close();
      assertEquals(0, metrics.snapshot().currentBytes());
    }
  }

  @Test
  void conversionsNeverTouchVectorData() {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
    try {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 8, state, governor, scope);
      vector.setInt(2, 42);
      long dataAddress = vector.dataSnapshot().address();
      long segmentViewsBefore = metrics.snapshot().segmentViews();

      SelectionVector source = SelectionVector.all(0, 8);
      SelectionVector destination = SelectionVector.uninitialized(8, governor, scope);
      source.convertTo(SelectionForm.BITMASK, destination, metrics);
      SelectionVector scratch = SelectionVector.uninitialized(8, governor, scope);
      destination.convertTo(scratch, metrics);

      assertEquals(dataAddress, vector.dataSnapshot().address());
      assertEquals(42, vector.getInt(2));
      // The conversions hand out exactly one new segment view each, never vector views.
      assertEquals(segmentViewsBefore + 2, metrics.snapshot().segmentViews());
      vector.close();
      source.close();
      destination.close();
      scratch.close();
      // The vector's own owners return with their scope.
      scope.close();
      assertEquals(0, metrics.snapshot().currentBytes());
    } finally {
      scope.close();
      allocator.close();
    }
  }

  @Test
  void conversionRejectionsLeaveTheDestinationUntouched() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();

      SelectionVector indexed = SelectionVector.indexed(new int[] {1}, 8, governor, scope);
      SelectionVector destination = SelectionVector.uninitialized(8, governor, scope);
      // Same-form conversion is rejected.
      assertThrows(
          IllegalArgumentException.class,
          () -> indexed.convertTo(SelectionForm.INDEXED, destination, metrics));
      // ALL sources must name a target form.
      SelectionVector allSource = SelectionVector.all(0, 8);
      assertThrows(IllegalStateException.class, () -> allSource.convertTo(destination, metrics));
      // Wrong scratch domain.
      SelectionVector wrongDomain = SelectionVector.uninitialized(7, governor, scope);
      assertThrows(
          IllegalArgumentException.class,
          () -> indexed.convertTo(SelectionForm.BITMASK, wrongDomain, metrics));
      // A plain ALL selection cannot own the off-heap result.
      SelectionVector plainAll = SelectionVector.all(0, 8);
      assertThrows(IllegalStateException.class, () -> indexed.convertTo(plainAll, metrics));
      // ALL as a target form is rejected.
      assertThrows(
          IllegalArgumentException.class,
          () -> indexed.convertTo(SelectionForm.ALL, destination, metrics));

      // The destination is still untouched uninitialized scratch.
      assertEquals(SelectionForm.ALL, destination.form());
      assertEquals(0, destination.start());
      assertEquals(8, destination.count());
      assertEquals(8, destination.selectedCount());
      assertEquals(0, metrics.snapshot().selectionConversions());
      indexed.close();
      allSource.close();
      destination.close();
      wrongDomain.close();
      plainAll.close();
      assertEquals(0, metrics.snapshot().currentBytes());
    }
  }

  @Test
  void conversionIsNeverCompactionAndOnlyExplicitCallsAccountCopiedBytes() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();

      SelectionVector bitmask =
          SelectionVector.bitmask(new long[] {(1L << 1) | (1L << 3)}, 2, 8, governor, scope);
      SelectionVector indexed = SelectionVector.uninitialized(8, governor, scope);
      SelectionVector scratch = SelectionVector.uninitialized(8, governor, scope);
      bitmask.convertTo(indexed, metrics);
      indexed.convertTo(scratch, metrics);

      // Conversions record selection metrics only: no compaction, no copied bytes of any reason.
      assertEquals(2, metrics.snapshot().selectionConversions());
      assertEquals(0, metrics.snapshot().compactions());
      assertEquals(0, metrics.snapshot().compactedBytes());
      assertEquals(0, metrics.snapshot().totalCopiedBytes());
      assertEquals(0, metrics.snapshot().decodedCopyBytes());
      assertEquals(0, metrics.snapshot().interopCopyBytes());
      assertEquals(0, metrics.snapshot().spillCopyBytes());

      // Only the explicit compaction boundary moves the COMPACT counters; its bytes are
      // attributed as COMPACT copied bytes inside the total.
      metrics.recordCompaction(3, 24);
      metrics.recordCopy(io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason.DECODE, 8);
      assertEquals(1, metrics.snapshot().compactions());
      assertEquals(24, metrics.snapshot().compactedBytes());
      assertEquals(32, metrics.snapshot().totalCopiedBytes());
      assertEquals(8, metrics.snapshot().decodedCopyBytes());
      assertEquals(
          24,
          metrics.snapshot().totalCopiedBytes()
              - metrics.snapshot().decodedCopyBytes()
              - metrics.snapshot().interopCopyBytes()
              - metrics.snapshot().spillCopyBytes()
              - metrics.snapshot().growCopyBytes());
      bitmask.close();
      indexed.close();
      scratch.close();
    }
  }

  @Test
  void uninitializedRequiresGovernorAndScope() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    assertThrows(
        IllegalArgumentException.class, () -> SelectionVector.uninitialized(-1, governor, null));
    assertThrows(
        IllegalArgumentException.class, () -> SelectionVector.uninitialized(4, governor, null));
    assertThrows(IllegalArgumentException.class, () -> SelectionVector.all(-1, 4));
    assertThrows(IllegalArgumentException.class, () -> SelectionVector.all(4, -1));
  }
}
