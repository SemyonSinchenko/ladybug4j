package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/** Writable-region tokens: one writer per vector unless disjoint ranges are declared. */
class WritableRegionTest {

  @Test
  void fullRangeTokenCoversTheWholeWindow() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, false), 4, state, governor, scope);
      WritableRegion region = vector.openWrite();
      assertEquals(0, region.fromRow());
      assertEquals(4, region.toRowExclusive());
      assertTrue(region.contains(0));
      assertTrue(region.contains(3));
      assertFalse(region.contains(-1));
      assertFalse(region.contains(4));
      region.checkWrite(0);
      region.checkWrite(3);
      assertThrows(IndexOutOfBoundsException.class, () -> region.checkWrite(-1));
      assertThrows(IndexOutOfBoundsException.class, () -> region.checkWrite(4));
      region.close();
      vector.close();
    }
  }

  @Test
  void rangeTokensValidateTheirBounds() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 8, state, governor, scope);
      WritableRegion region = vector.openWrite(2, 6);
      assertEquals(2, region.fromRow());
      assertEquals(6, region.toRowExclusive());
      assertTrue(region.contains(2));
      assertFalse(region.contains(1));
      assertFalse(region.contains(6));
      region.checkWrite(5);
      assertThrows(IndexOutOfBoundsException.class, () -> region.checkWrite(1));
      assertThrows(IndexOutOfBoundsException.class, () -> region.checkWrite(6));
      assertThrows(IndexOutOfBoundsException.class, () -> vector.openWrite(-1, 4));
      assertThrows(IndexOutOfBoundsException.class, () -> vector.openWrite(4, 3));
      assertThrows(IndexOutOfBoundsException.class, () -> vector.openWrite(0, 9));
      vector.close();
    }
  }

  @Test
  void overlappingTokensAreRejectedWithoutAnyStateChange() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 8, state, governor, scope);
      WritableRegion first = vector.openWrite(2, 6);
      assertThrows(IllegalStateException.class, () -> vector.openWrite(0, 8));
      assertThrows(IllegalStateException.class, () -> vector.openWrite(4, 8));
      assertThrows(IllegalStateException.class, () -> vector.openWrite(0, 3));
      assertThrows(IllegalStateException.class, () -> vector.openWrite());
      // The rejected openings changed nothing: the first token still holds exactly its range.
      first.checkWrite(2);
      assertThrows(IndexOutOfBoundsException.class, () -> first.checkWrite(6));
      // Adjacent disjoint ranges are accepted while the first token is live.
      WritableRegion before = vector.openWrite(0, 2);
      WritableRegion after = vector.openWrite(6, 8);
      before.checkWrite(1);
      after.checkWrite(7);
      first.close();
      // Closing a token releases its claim; the same range can be opened again.
      WritableRegion reopened = vector.openWrite(2, 6);
      reopened.checkWrite(2);
      vector.close();
    }
  }

  @Test
  void closeIsIdempotentAndReleasesTheClaimExactlyOnce() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 4, state, governor, scope);
      WritableRegion region = vector.openWrite();
      region.close();
      region.close();
      assertThrows(IllegalStateException.class, () -> region.checkWrite(0));
      WritableRegion replacement = vector.openWrite();
      replacement.checkWrite(3);
      vector.close();
    }
  }

  @Test
  void tokensAreRejectedOnAClosedVector() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 4, state, governor, scope);
      WritableRegion region = vector.openWrite();
      vector.close();
      assertThrows(IllegalStateException.class, () -> vector.openWrite(0, 2));
      region.close();
    }
  }
}
