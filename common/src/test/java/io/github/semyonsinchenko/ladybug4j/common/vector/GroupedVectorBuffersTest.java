package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.ExecutionRegion;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.RegionFallback;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Vector buffers grouped where rounding costs nothing (change 104.5 design D3): which buffers share
 * an owner, that grouped buffers read as fresh ones, and that UTF-8 data growth leaves the group.
 */
class GroupedVectorBuffersTest {

  private static final List<VectorLayout> LAYOUTS =
      List.of(
          VectorLayout.fixedWidth(1, true),
          VectorLayout.fixedWidth(2, false),
          VectorLayout.fixedWidth(4, true),
          VectorLayout.fixedWidth(8, true),
          VectorLayout.fixedWidth(16, true),
          VectorLayout.booleanLayout(true),
          VectorLayout.booleanLayout(false),
          VectorLayout.utf8(true),
          VectorLayout.internalId(true),
          VectorLayout.internalId(false));

  private MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  /** The vector's buffer segments other than validity and UTF-8 data. */
  private static List<MemorySegment> mainSegments(ValueVector vector) {
    return switch (vector.layout().form()) {
      case FIXED_WIDTH, BOOLEAN -> List.of(vector.dataSnapshot());
      case UTF8 -> List.of(vector.offsetData());
      case INTERNAL_ID -> List.of(vector.tableIdData(), vector.idOffsetData());
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED -> throw new AssertionError();
    };
  }

  private static long[] expectedMainBytes(VectorLayout layout, int capacity) {
    return switch (layout.form()) {
      case FIXED_WIDTH -> new long[] {VectorAllocators.allocationBytes(layout.dataBytes(capacity))};
      // Bitmaps carry readable padding past their last bit (change 124.11, design D1).
      case BOOLEAN -> new long[] {VectorAllocators.allocationBytes(Validity.paddedBytes(capacity))};
      case UTF8 -> new long[] {VectorAllocators.allocationBytes(layout.offsetBytes(capacity))};
      case INTERNAL_ID ->
          new long[] {
            VectorAllocators.allocationBytes(layout.tableIdBytes(capacity)),
            VectorAllocators.allocationBytes(layout.idOffsetBytes(capacity))
          };
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED -> throw new AssertionError();
    };
  }

  private int ownersOf(VectorLayout layout, int capacity) {
    try (MemoryScope stateScope = MemoryScope.create("state", ScopeRole.WORKER);
        MemoryScope scope = MemoryScope.create("vector", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(capacity, governor, stateScope);
      ValueVector vector = ValueVector.allocate(layout, capacity, state, governor, scope);
      int owners = scope.registeredOwners();
      vector.close();
      return owners;
    }
  }

  @Test
  void buffersShareAnOwnerOnlyWhereRoundingCostsNothing() {
    // Small vectors: every buffer in one group, plus the separate UTF-8 data owner.
    assertEquals(1, ownersOf(VectorLayout.fixedWidth(8, true), 8));
    assertEquals(1, ownersOf(VectorLayout.internalId(true), 8));
    assertEquals(2, ownersOf(VectorLayout.utf8(true), 8));
    // Default capacity: 16 384 value bytes and 256 validity bytes would round to 32 KiB.
    assertEquals(2, ownersOf(VectorLayout.fixedWidth(8, true), 2048));
    // The table-ID and offset arrays share 32 KiB exactly; validity stays on its own.
    assertEquals(2, ownersOf(VectorLayout.internalId(true), 2048));
    assertEquals(1, ownersOf(VectorLayout.internalId(false), 2048));
    assertEquals(1, ownersOf(VectorLayout.fixedWidth(8, false), 2048));
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void groupedBuffersReadAsFreshBuffersOverDirtyMemory(SegmentLifetimeMode mode) {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
    for (VectorLayout layout : LAYOUTS) {
      for (int capacity : new int[] {8, 100, 2048}) {
        // Dirty the allocator's memory with a vector of the same shape first.
        try (MemoryScope stateScope = MemoryScope.create("state", ScopeRole.WORKER);
            MemoryScope scope = MemoryScope.create("dirty", ScopeRole.WORKER)) {
          DataChunkState state = DataChunkState.create(capacity, governor, stateScope);
          ValueVector dirty = ValueVector.allocate(layout, capacity, state, governor, scope);
          for (MemorySegment segment : mainSegments(dirty)) {
            segment.fill((byte) 0xA5);
          }
          if (layout.nullable()) {
            dirty.validityData().fill((byte) 0x5A);
          }
          dirty.close();
        }
        try (MemoryScope stateScope = MemoryScope.create("state", ScopeRole.WORKER);
            MemoryScope scope = MemoryScope.create("fresh", ScopeRole.WORKER)) {
          DataChunkState state = DataChunkState.create(capacity, governor, stateScope);
          ValueVector vector = ValueVector.allocate(layout, capacity, state, governor, scope);
          String label = layout + " capacity " + capacity;
          List<MemorySegment> main = mainSegments(vector);
          long[] expected = expectedMainBytes(layout, capacity);
          for (int b = 0; b < main.size(); b++) {
            MemorySegment segment = main.get(b);
            assertEquals(expected[b], segment.byteSize(), label + " buffer " + b + " size");
            for (long i = 0; i < segment.byteSize(); i++) {
              assertEquals(0, segment.get(ValueLayout.JAVA_BYTE, i), label + " byte " + i);
            }
          }
          if (layout.nullable()) {
            MemorySegment validity = vector.validitySegment();
            assertEquals(
                VectorAllocators.allocationBytes(Validity.paddedBytes(capacity)),
                validity.byteSize(),
                label + " validity size");
            long bits = validity.byteSize() << 3;
            for (long bit = 0; bit < bits; bit++) {
              assertEquals(bit < capacity, Validity.isValid(validity, bit), label + " bit " + bit);
            }
          }
          assertFalse(vector.mayHaveNulls(), label);
          if (layout.form() == VectorLayout.Form.UTF8) {
            assertEquals(0, ((AuxiliaryBuffer.Utf8Aux) vector.auxiliary()).cursor(), label);
          }
          vector.close();
        }
      }
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void vectorsAllocatedTogetherShareOneValidityOwner(SegmentLifetimeMode mode) {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
    List<VectorLayout> layouts =
        List.of(
            VectorLayout.fixedWidth(8, true),
            VectorLayout.internalId(true),
            VectorLayout.fixedWidth(8, false),
            VectorLayout.fixedWidth(4, true));
    try (MemoryScope stateScope = MemoryScope.create("state", ScopeRole.WORKER);
        MemoryScope scope = MemoryScope.create("vectors", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(2048, governor, stateScope);
      ValueVector[] vectors = ValueVector.allocateAll(layouts, 2048, state, governor, scope);
      // Three value owners, one internal-ID array pair, and one validity group for three vectors.
      assertEquals(5, scope.registeredOwners());
      MemoryOwner validity = vectors[0].validityBufferForPublication().owner();
      assertSame(validity, vectors[1].validityBufferForPublication().owner());
      assertSame(validity, vectors[3].validityBufferForPublication().owner());
      for (ValueVector vector : vectors) {
        vector.setBaseAndCount(0, 2048);
        assertFalse(vector.mayHaveNulls());
      }
      vectors[0].setNull(5);
      vectors[3].setNull(2047);
      for (int row = 0; row < 2048; row++) {
        assertEquals(row == 5, vectors[0].isNull(row), "vector 0 row " + row);
        assertFalse(vectors[1].isNull(row), "vector 1 row " + row);
        assertEquals(row == 2047, vectors[3].isNull(row), "vector 3 row " + row);
      }
      for (ValueVector vector : vectors) {
        vector.close();
      }
    }
    ExecutionEnd.release(governor);
    assertEquals(0, governor.metrics().snapshot().currentBytes());
  }

  @Test
  void aFailedAllocateAllLeavesNoOwner() {
    MemoryGovernor small = new MemoryGovernor(40_000, new MemoryMetrics());
    try (MemoryScope stateScope = MemoryScope.create("state", ScopeRole.WORKER);
        MemoryScope scope = MemoryScope.create("vectors", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(2048, small, stateScope);
      long before = small.metrics().snapshot().currentBytes();
      List<VectorLayout> layouts =
          List.of(
              VectorLayout.fixedWidth(8, true),
              VectorLayout.fixedWidth(8, true),
              VectorLayout.fixedWidth(8, true));
      assertThrows(
          RuntimeException.class,
          () -> ValueVector.allocateAll(layouts, 2048, state, small, scope));
      assertEquals(0, scope.registeredOwners());
      assertEquals(before, small.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void utf8DataGrowthLeavesTheGroup() {
    try (MemoryScope stateScope = MemoryScope.create("state", ScopeRole.WORKER);
        MemoryScope scope = MemoryScope.create("vector", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(8, governor, stateScope);
      ValueVector vector = ValueVector.allocate(VectorLayout.utf8(true), 8, state, governor, scope);
      MemoryOwner group = vector.validityBufferForPublication().owner();
      MemoryOwner data = vector.valueBufferForPublication().owner();
      assertNotSame(group, data, "UTF-8 data is never a group member");
      assertEquals(2, scope.registeredOwners());
      byte[] text = "x".repeat(5000).getBytes(StandardCharsets.UTF_8);
      for (int i = 0; i < 8; i++) {
        vector.appendUtf8(i, text);
      }
      MemoryOwner grown = vector.valueBufferForPublication().owner();
      assertNotSame(data, grown, "the data buffer moved to a new owner");
      assertSame(group, vector.validityBufferForPublication().owner(), "offsets and validity stay");
      assertEquals(2, scope.registeredOwners(), "the replaced data owner is released");
      vector.setBaseAndCount(0, 8);
      for (int i = 0; i < 8; i++) {
        assertEquals(5000, vector.utf8Length(i), "row " + i);
      }
      vector.close();
    }
  }

  @Test
  void theFirstUtf8BytesOfAnEmptyDataRegionAreNoGrowth() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor region =
        new MemoryGovernor(Long.MAX_VALUE, metrics, SegmentLifetimeMode.EXECUTION_REGION);
    try (MemoryScope scope = MemoryScope.create("vector", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(4, region, scope);
      ValueVector vector = ValueVector.allocate(VectorLayout.utf8(true), 4, state, region, scope);
      vector.appendUtf8(0, "ok".getBytes(StandardCharsets.UTF_8));
      assertTrue(vector.valueBufferForPublication().owner().isRegionMember());
      assertEquals(0, metrics.regionSnapshot().fallbacks(RegionFallback.GROWTH));
      long threshold = region.region().growthThresholdBytes();
      vector.appendUtf8(1, new byte[(int) threshold]);
      assertFalse(vector.valueBufferForPublication().owner().isRegionMember());
      assertEquals(1, metrics.regionSnapshot().fallbacks(RegionFallback.GROWTH));
      vector.close();
    }
    ExecutionEnd.release(region);
    assertEquals(0L, metrics.snapshot().currentBytes());
    assertEquals(2, metrics.snapshot().arenasClosed(), "the region's and the grown buffer's");
  }

  @Test
  void deniedSmallGrowthInARegionLeavesTheOldDataUsable() {
    MemoryMetrics metrics = new MemoryMetrics();
    long chunk = ExecutionRegion.Settings.DEFAULT_CHUNK_BYTES;
    MemoryGovernor region =
        new MemoryGovernor(chunk + 4096, metrics, SegmentLifetimeMode.EXECUTION_REGION);
    try (MemoryScope scope = MemoryScope.create("vector", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(4, region, scope);
      ValueVector vector = ValueVector.allocate(VectorLayout.utf8(true), 4, state, region, scope);
      vector.appendUtf8(0, "ok".getBytes(StandardCharsets.UTF_8));
      // Fill the first chunk, so the next slice needs a chunk the limit does not admit.
      MemoryOwner filler =
          MemoryOwner.allocate(
              VectorAllocators.allocator(), chunk / 2, MemoryPurpose.DATA, region, scope);
      MemoryOwner rest =
          MemoryOwner.allocate(
              VectorAllocators.allocator(), chunk / 4, MemoryPurpose.DATA, region, scope);
      // Below the growth threshold after rounding, so the growth asks the region, which needs a
      // chunk over the limit; the limit fallback is then denied as well.
      long grownTo = region.region().growthThresholdBytes() / 2 - 64;
      assertThrows(
          IllegalStateException.class, () -> vector.appendUtf8(1, new byte[(int) grownTo]));
      assertEquals(0, metrics.regionSnapshot().fallbacks(RegionFallback.GROWTH));
      assertEquals(1, metrics.regionSnapshot().fallbacks(RegionFallback.LIMIT));
      assertEquals(2, vector.utf8Length(0));
      assertEquals('o', vector.utf8Bytes(0).get(ValueLayout.JAVA_BYTE, 0));
      vector.appendUtf8(1, "k".getBytes(StandardCharsets.UTF_8));
      assertEquals(1, vector.utf8Length(1));
      vector.close();
      filler.close();
      rest.close();
    }
    ExecutionEnd.release(region);
    assertEquals(0L, metrics.snapshot().currentBytes());
    assertEquals(metrics.snapshot().arenasCreated(), metrics.snapshot().arenasClosed());
  }
}
