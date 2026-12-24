package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.lang.management.ManagementFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A semi mask's words are governed off-heap memory, so building a mask over a large table allocates
 * no heap array sized by the table, and closing it returns its bytes.
 */
class SemiMaskMemoryTest {

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

  @Tag("allocation")
  @Test
  void aLargeMaskAllocatesNoHeapSizedByItsTable() {
    long offsets = 10_000_000;
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("semi-mask-memory", ScopeRole.QUERY)) {
      // Warm the allocation path, so class loading is not measured.
      SemiMask.create(64, governor, scope).close();
      long thread = Thread.currentThread().threadId();
      long before = THREADS.getThreadAllocatedBytes(thread);
      SemiMask mask = SemiMask.create(offsets - 1, governor, scope);
      long heap = THREADS.getThreadAllocatedBytes(thread) - before;
      assertTrue(heap < 1024, heap + " heap bytes for a mask of " + offsets + " offsets");
      // A mask over a large table starts as a list of offsets.
      assertEquals(SemiMask.SPARSE_MAX_ENTRIES * (long) Long.BYTES, mask.byteSize());
      assertTrue(governor.outstandingBytes() >= mask.byteSize(), "the words are governed");
      mask.mask(offsets - 1);
      mask.enable();
      assertEquals(1, mask.getNumMaskedNodes());
      assertTrue(mask.isMasked(offsets - 1));
      // Overflowing the list allocates the governed bitmap, still no heap sized by the table.
      before = THREADS.getThreadAllocatedBytes(thread);
      for (int i = 0; i <= SemiMask.SPARSE_MAX_ENTRIES; i++) {
        mask.mask((long) i * 7919);
      }
      heap = THREADS.getThreadAllocatedBytes(thread) - before;
      assertTrue(heap < 1024, heap + " heap bytes to turn the mask into a bitmap");
      assertEquals(((offsets - 1) / 64 + 1) * Long.BYTES, mask.byteSize());
      assertTrue(governor.outstandingBytes() >= mask.byteSize(), "the words are governed");
      mask.enable();
      assertEquals(SemiMask.SPARSE_MAX_ENTRIES + 2, mask.getNumMaskedNodes());
      mask.close();
      mask.close();
      assertEquals(0, governor.outstandingBytes(), "closing returns the words");
    }
  }
}
