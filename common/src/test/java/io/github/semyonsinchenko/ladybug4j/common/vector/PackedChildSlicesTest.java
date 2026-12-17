package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.lang.foreign.MemorySegment;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/**
 * Packed parent/child slices: ordered parent positions, ordered slice recovery including zero-child
 * parents, the first-zero/monotonic/terminal invariants, rejection before any allocation, the owned
 * off-heap buffers, and the independence from the live output selection.
 */
class PackedChildSlicesTest {

  @Test
  void multipleParentsWithZeroChildParentsRecoverOrderedSlices() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      // Three served parents at bound positions 1, 4, and 7 producing 2, 0, and 1 children.
      PackedChildSlices slices =
          PackedChildSlices.validate(
              new int[] {1, 4, 7}, new long[] {0L, 2L, 2L, 3L}, 3, 8, governor, scope);
      assertEquals(3, slices.parentCount());
      assertEquals(1, slices.parentPosition(0));
      assertEquals(4, slices.parentPosition(1));
      assertEquals(7, slices.parentPosition(2));
      assertEquals(0L, slices.parentChildStart(0));
      assertEquals(2L, slices.parentChildCount(0));
      assertEquals(2L, slices.parentChildStart(1));
      assertEquals(0L, slices.parentChildCount(1));
      assertEquals(2L, slices.parentChildStart(2));
      assertEquals(1L, slices.parentChildCount(2));
      assertEquals(3L, slices.childCount());
      // The descriptor owns an off-heap prefix buffer with the exact validated content, and an
      // off-heap parent-position buffer.
      MemorySegment offsets = slices.prefixOffsets();
      assertTrue(offsets.isNative(), "the prefix buffer must be off-heap");
      assertEquals(0L, offsets.getAtIndex(NativeLayouts.LE_LONG, 0));
      assertEquals(2L, offsets.getAtIndex(NativeLayouts.LE_LONG, 1));
      assertEquals(2L, offsets.getAtIndex(NativeLayouts.LE_LONG, 2));
      assertEquals(3L, offsets.getAtIndex(NativeLayouts.LE_LONG, 3));
      slices.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void rejectedOffsetAllocationLeavesNoNativeBytes() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      // The limit admits the int32 parent-position buffer (3 entries round to 16 bytes) but not the
      // int64 offset buffer (4 entries round to 32 bytes).
      MemoryGovernor governor = new MemoryGovernor(30, new MemoryMetrics());
      try {
        assertThrows(
            IllegalStateException.class,
            () ->
                PackedChildSlices.validate(
                    new int[] {0, 2, 4}, new long[] {0L, 1L, 2L, 3L}, 3, 8, governor, scope));
        assertEquals(0, governor.metrics().snapshot().currentBytes());
      } finally {
        scope.close();
      }
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void emptyParentSetAcceptsAnAllEmptyPrefix() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      PackedChildSlices slices =
          PackedChildSlices.validate(new int[0], new long[] {0L}, 0, 8, governor, scope);
      assertEquals(0, slices.parentCount());
      assertEquals(0L, slices.childCount());
      assertEquals(0L, slices.prefixOffsets().getAtIndex(NativeLayouts.LE_LONG, 0));
      slices.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void invariantsAreRejectedBeforeAnyAllocation() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      long baseline = allocator.getAllocatedMemory();

      assertThrows(
          IllegalArgumentException.class,
          () -> PackedChildSlices.validate(null, new long[4], 3, 8, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () -> PackedChildSlices.validate(new int[3], null, 3, 8, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              PackedChildSlices.validate(new int[3], new long[] {0L, 1L}, -1, 8, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              PackedChildSlices.validate(
                  new int[] {0, 2, 8}, new long[] {0L, 1L, 2L, 3L}, 3, 8, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              PackedChildSlices.validate(
                  new int[] {0, 2, 2}, new long[] {0L, 1L, 2L, 3L}, 3, 8, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              PackedChildSlices.validate(
                  new int[] {0, 2, 4}, new long[] {1L, 2L, 3L, 4L}, 3, 8, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              PackedChildSlices.validate(
                  new int[] {0, 2, 4}, new long[] {0L, 2L, 1L, 3L}, 3, 8, governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              PackedChildSlices.validate(
                  new int[] {0, 2, 4}, new long[] {0L, 1L, 2L, 5L}, 3, 8, governor, scope));
      // Every rejected request allocated nothing.
      assertEquals(baseline, allocator.getAllocatedMemory());
    }
  }

  @Test
  void descriptorCopiesScratchSoCallerMutationIsInvisible() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      int[] positions = {0, 1};
      long[] offsets = {0L, 1L, 2L};
      PackedChildSlices slices =
          PackedChildSlices.validate(positions, offsets, 2, 8, governor, scope);
      positions[0] = 7;
      offsets[1] = 99L;
      assertEquals(0, slices.parentPosition(0));
      assertEquals(1L, slices.parentChildCount(0));
      assertEquals(2L, slices.childCount());
      slices.close();
    }
  }

  @Test
  void closeReleasesBothOwnedBuffersExactlyOnce() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      PackedChildSlices slices =
          PackedChildSlices.validate(
              new int[] {0, 1}, new long[] {0L, 1L, 2L}, 2, 8, governor, scope);
      assertTrue(governor.metrics().snapshot().currentBytes() > 0, "buffers are live");
      slices.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
      slices.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void consistencyCheckRejectsUnpublishedWriterChangesAndStaleChildCounts() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      PackedChildSlices slices =
          PackedChildSlices.validate(
              new int[] {0, 1}, new long[] {0L, 1L, 2L}, 2, 8, governor, scope);
      slices.validateConsistency(2);
      assertThrows(IllegalStateException.class, () -> slices.validateConsistency(1));

      // Readers cannot rewrite published offsets: their view is read-only.
      assertThrows(
          IllegalArgumentException.class,
          () -> slices.prefixOffsets().setAtIndex(NativeLayouts.LE_LONG, 2, 5L));
      // A writer change not published again fails the re-check at publication.
      slices.writeOffset(2, 5L);
      assertThrows(IllegalStateException.class, () -> slices.validateConsistency(2));
      slices.close();
      assertThrows(IllegalStateException.class, () -> slices.parentChildStart(0));
    }
  }

  @Test
  void indexAccessorsRejectOutOfRangeAndClosedDescriptors() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      PackedChildSlices slices =
          PackedChildSlices.validate(
              new int[] {0, 1}, new long[] {0L, 1L, 2L}, 2, 8, governor, scope);
      assertThrows(IndexOutOfBoundsException.class, () -> slices.parentPosition(-1));
      assertThrows(IndexOutOfBoundsException.class, () -> slices.parentPosition(2));
      assertThrows(IndexOutOfBoundsException.class, () -> slices.parentChildStart(2));
      slices.close();
      assertThrows(IllegalStateException.class, () -> slices.parentPosition(0));
      assertThrows(IllegalStateException.class, slices::parentCount);
      assertThrows(IllegalStateException.class, slices::prefixOffsets);
    }
  }

  @Test
  void writerReusesStateBuffersAndClearsStaleSlices() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunk chunk = DataChunk.create(128, governor, scope);
      chunk.reset(5);
      PackedSliceWriter writer = chunk.packedSliceWriter();
      write(writer, new int[] {9, 2, 30}, new long[] {0, 2, 2, 5}, 64);
      PackedChildSlices first = chunk.state().packedSlices();
      assertEquals(3, first.parentCount());
      assertEquals(2, first.parentPosition(1));
      chunk.validateForPublication();
      long retained = governor.metrics().snapshot().currentBytes();

      // The next batch serves fewer parents: the stale third parent is gone.
      chunk.reset(1);
      assertEquals(null, chunk.state().packedSlices());
      write(writer, new int[] {4}, new long[] {0, 1}, 64);
      PackedChildSlices second = chunk.state().packedSlices();
      assertSame(first, second, "one reusable descriptor per state");
      assertEquals(1, second.parentCount());
      assertThrows(IndexOutOfBoundsException.class, () -> second.parentPosition(1));
      assertEquals(1L, second.childCount());
      chunk.validateForPublication();
      assertEquals(retained, governor.metrics().snapshot().currentBytes(), "buffers are reused");

      // Growth past the retained capacity reallocates once, geometrically.
      int parents = 100;
      int[] many = new int[parents];
      long[] prefix = new long[parents + 1];
      for (int p = 0; p < parents; p++) {
        many[p] = parents - 1 - p;
        prefix[p + 1] = p + 1;
      }
      chunk.reset(parents);
      write(writer, many, prefix, parents);
      assertEquals(parents, chunk.state().packedSlices().parentCount());
      assertEquals(0, chunk.state().packedSlices().parentPosition(parents - 1));
      chunk.validateForPublication();
      chunk.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void rejectedWriterPublicationInstallsNothing() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunk chunk = DataChunk.create(8, governor, scope);
      chunk.reset(3);
      PackedSliceWriter writer = chunk.packedSliceWriter();
      write(writer, new int[] {0, 2, 4}, new long[] {0, 1, 2, 3}, 8);
      int[][] badPositions = {{0, 2, 8}, {0, 2, 2}, {-1, 2, 4}, {0, 2, 4}, {0, 2, 4}, {0, 2, 4}};
      long[][] badOffsets = {
        {0, 1, 2, 3}, {0, 1, 2, 3}, {0, 1, 2, 3}, {1, 2, 3, 3}, {0, 2, 1, 3}, {0, 1, 2, 5}
      };
      long[] childCounts = {3, 3, 3, 3, 3, 3};
      for (int c = 0; c < badPositions.length; c++) {
        int[] positions = badPositions[c];
        long[] offsets = badOffsets[c];
        long children = childCounts[c];
        assertThrows(
            IllegalArgumentException.class, () -> write(writer, positions, offsets, 8, children));
        assertEquals(null, chunk.state().packedSlices(), "case " + c);
      }
      // The duplicate check leaves no stale marks behind: a valid write still publishes.
      write(writer, new int[] {2, 0, 4}, new long[] {0, 1, 2, 3}, 8);
      chunk.validateForPublication();
      assertThrows(IllegalStateException.class, () -> writer.publish(3));
      writer.begin(1, 8);
      assertThrows(IndexOutOfBoundsException.class, () -> writer.setParentPosition(1, 0));
      assertThrows(IndexOutOfBoundsException.class, () -> writer.setPrefixOffset(2, 0));
      chunk.close();
    }
  }

  @Test
  void singleParentPublicationMatchesTheGeneralWriteAndChecksItsDomain() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunk chunk = DataChunk.create(8, governor, scope);
      chunk.reset(5);
      PackedSliceWriter writer = chunk.packedSliceWriter();
      // A stale multi-parent descriptor is replaced whole.
      write(writer, new int[] {0, 2, 4}, new long[] {0, 1, 2, 5}, 8);
      chunk.reset(5);
      writer.publishSingle(6, 8, 5);
      PackedChildSlices slices = chunk.state().packedSlices();
      assertEquals(1, slices.parentCount());
      assertEquals(6, slices.parentPosition(0));
      assertEquals(0L, slices.parentChildStart(0));
      assertEquals(5L, slices.parentChildCount(0));
      assertEquals(5L, slices.childCount());
      chunk.validateForPublication();

      // Zero children is a valid one-parent descriptor.
      chunk.reset(0);
      writer.publishSingle(0, 8, 0);
      assertEquals(0L, chunk.state().packedSlices().childCount());
      chunk.validateForPublication();

      // Out-of-domain positions, a negative count, and an oversized domain install nothing.
      chunk.reset(1);
      assertThrows(IllegalArgumentException.class, () -> writer.publishSingle(8, 8, 1));
      assertEquals(null, chunk.state().packedSlices());
      assertThrows(IllegalArgumentException.class, () -> writer.publishSingle(-1, 8, 1));
      assertThrows(IllegalArgumentException.class, () -> writer.publishSingle(0, 8, -1));
      assertThrows(
          IllegalArgumentException.class, () -> writer.publishSingle(0, Integer.MAX_VALUE, 1));
      assertEquals(null, chunk.state().packedSlices());
      // A begun general write is abandoned by a single publication.
      writer.begin(2, 8);
      writer.publishSingle(3, 8, 1);
      assertThrows(IllegalStateException.class, () -> writer.publish(1));
      assertEquals(3, chunk.state().packedSlices().parentPosition(0));
      chunk.close();
    }
  }

  @Test
  void parentDomainsBeyondTheLargestVectorCapacityAreRejected() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      long before = governor.metrics().snapshot().currentBytes();
      // The duplicate check sizes a heap bitset from the domain, so the domain is bounded first.
      IllegalArgumentException standalone =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  PackedChildSlices.validate(
                      new int[] {0}, new long[] {0L, 1L}, 1, Integer.MAX_VALUE, governor, scope));
      assertTrue(standalone.getMessage().contains("largest vector capacity"));
      assertEquals(before, governor.metrics().snapshot().currentBytes());

      DataChunk chunk = DataChunk.create(8, governor, scope);
      chunk.reset(1);
      PackedSliceWriter writer = chunk.packedSliceWriter();
      assertThrows(
          IllegalArgumentException.class, () -> writer.begin(1, Limits.MAX_VECTOR_CAPACITY + 1));
      assertThrows(IllegalStateException.class, () -> writer.publish(1), "nothing was begun");
      assertEquals(null, chunk.state().packedSlices());
      write(writer, new int[] {0}, new long[] {0, 1}, 8);
      chunk.validateForPublication();
      chunk.close();
    }
  }

  private static void write(PackedSliceWriter writer, int[] positions, long[] offsets, int domain) {
    write(writer, positions, offsets, domain, offsets[positions.length]);
  }

  private static void write(
      PackedSliceWriter writer, int[] positions, long[] offsets, int domain, long children) {
    writer.begin(positions.length, domain);
    for (int i = 0; i < positions.length; i++) {
      writer.setParentPosition(i, positions[i]);
    }
    for (int i = 0; i <= positions.length; i++) {
      writer.setPrefixOffset(i, offsets[i]);
    }
    writer.publish(children);
  }
}
