package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/** Off-heap rebuild storage: growth, release order, denial, and close. */
class RebuildMemoryTest {

  @Test
  void storesGrowGeometricallyAndKeepTheirValues() {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    RebuildMemory memory = new RebuildMemory(governor, "growth");
    RebuildMemory.LongStore longs = new RebuildMemory.LongStore(memory, "longs", 2);
    RebuildMemory.IntStore ints = new RebuildMemory.IntStore(memory, "ints", 2);
    RebuildMemory.ByteStore bytes = new RebuildMemory.ByteStore(memory, "bytes", 2);
    for (int i = 0; i < 9; i++) {
      longs.add(i * 1_000_000_007L);
      ints.add(-i);
    }
    int offset = bytes.add(new byte[] {1, 2, 3, 4, 5}, 5);
    assertEquals(16, longs.capacity());
    assertEquals(16, ints.capacity());
    assertEquals(8, bytes.capacity());
    assertEquals(0, offset);
    for (int i = 0; i < 9; i++) {
      assertEquals(i * 1_000_000_007L, longs.get(i));
      assertEquals(-i, ints.get(i));
    }
    assertEquals(5, bytes.get(4));
    assertEquals(3, memory.allocationCount(), "each growth released the replaced buffer");
    assertEquals(16 * 8 + 16 * 4 + 8, memory.bytes());
    assertEquals(memory.bytes(), governor.outstandingBytes());
    memory.close();
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void growthReleasesTheOldBufferOnlyAfterTheCopy() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(1L << 20, metrics);
    RebuildMemory memory = new RebuildMemory(governor, "release-order");
    RebuildMemory.LongStore longs = new RebuildMemory.LongStore(memory, "longs", 64);
    for (int i = 0; i < 65; i++) {
      longs.add(i);
    }
    // Old (512 B) and new (1 KiB) buffers coexisted during the copy.
    assertEquals(512 + 1024, metrics.highWaterBytes());
    assertEquals(1024, governor.outstandingBytes());
    assertEquals(64, longs.get(64));
    memory.close();
  }

  @Test
  void deniedGrowthPublishesNothingAndKeepsThePreviousBuffer() {
    MemoryGovernor governor = new MemoryGovernor(1024, new MemoryMetrics());
    RebuildMemory memory = new RebuildMemory(governor, "denied");
    RebuildMemory.LongStore longs = new RebuildMemory.LongStore(memory, "longs", 64);
    for (int i = 0; i < 64; i++) {
      longs.add(i);
    }
    MemorySegment before = longs.segment();
    IndexRebuildDeniedException denied =
        assertThrows(IndexRebuildDeniedException.class, () -> longs.add(64));
    assertTrue(denied.budgetDenial());
    assertEquals(64, longs.size());
    assertEquals(before, longs.segment());
    assertEquals(63, longs.get(63));
    assertEquals(1, memory.allocationCount());
    assertEquals(512, governor.outstandingBytes());
    memory.close();
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void entryLimitDenialIsNotABudgetDenial() {
    IndexRebuildDeniedException denied =
        assertThrows(
            IndexRebuildDeniedException.class,
            () -> IndexSizes.grownCapacity(Integer.MAX_VALUE / 2 + 1, "slots"));
    assertFalse(denied.budgetDenial());
    assertTrue(denied.getMessage().contains("entry limit"), denied.getMessage());
  }

  @Test
  void closeReleasesEveryByteAndClosesTheScopeWithoutALeak() {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    RebuildMemory memory = new RebuildMemory(governor, "close");
    new RebuildMemory.ByteStore(memory, "arena", 100).add(new byte[] {7}, 1);
    memory.allocateInts(10, "permutation");
    memory.allocateLongs(3, "rows");
    MemorySegment rows = memory.allocateLongs(3, "more rows").segment();
    assertEquals(4, memory.scope().registeredOwners());
    memory.close();
    assertTrue(memory.scope().isClosed());
    assertEquals(0, memory.scope().registeredLeases());
    assertEquals(0, memory.bytes());
    assertEquals(0, governor.outstandingBytes());
    assertThrows(
        IllegalStateException.class, () -> rows.get(java.lang.foreign.ValueLayout.JAVA_LONG, 0));
    assertThrows(IllegalStateException.class, () -> memory.allocateLongs(1, "after close"));
    memory.close();
  }
}
