package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/**
 * Pins admission against the pinned Arrow allocator across its 16 MiB chunk size: below it the
 * allocator rounds to a power of two, at or above it the capacity is the request itself. Admission
 * must reserve exactly that capacity, or every data-sized allocation above 16 MiB that is not a
 * power of two fails.
 */
class AllocationRoundingProbeTest {

  private static final long[] SIZES = {
    1, 3, (1L << 24) - 1, 1L << 24, (1L << 24) + 1, 24_250_000, 1L << 25, (1L << 25) + 1
  };

  private static final long[] EXPECTED_CAPACITIES = {
    2, 4, 1L << 24, 1L << 24, (1L << 24) + 1, 24_250_000, 1L << 25, (1L << 25) + 1
  };

  @Test
  void sharedAllocatorCapacityEqualsTheReservedTarget() {
    probe(VectorAllocators.allocator());
  }

  @Test
  void defaultAllocatorCapacityEqualsTheReservedTarget() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      probe(allocator);
    }
  }

  private static void probe(BufferAllocator allocator) {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("probe", ScopeRole.WORKER)) {
      for (int i = 0; i < SIZES.length; i++) {
        long size = SIZES[i];
        long expected = EXPECTED_CAPACITIES[i];
        assertEquals(expected, MemorySizes.roundedAllocationBytes(size), "mirror of " + size);
        MemoryOwner owner =
            MemoryOwner.allocate(allocator, size, MemoryPurpose.SCRATCH, governor, scope);
        assertEquals(expected, owner.size(), "capacity of " + size);
        assertEquals(
            expected, governor.metrics().snapshot().currentBytes(), "governor bytes of " + size);
        owner.close();
        assertEquals(0, governor.metrics().snapshot().currentBytes(), "after close of " + size);
      }
    }
  }
}
