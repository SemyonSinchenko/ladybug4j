package io.github.semyonsinchenko.ladybug4j.common.memory.smoke;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorSpecies;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/**
 * Address stability, bounds and Vector API access of Arrow-owned buffers through the production
 * owner/lease boundary (project/build "Arrow and FFM address-stability smoke").
 */
class ArrowSegmentAdapterTest {

  private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_256;

  @Test
  void oneAddressFromAllocationThroughVectorLoadStore() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("smoke", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 1024, MemoryPurpose.DATA, governor, scope);
      try (BufferLease first = owner.lease();
          BufferLease second = owner.lease()) {
        MemorySegment view = first.segment();
        assertEquals(view.address(), second.segment().address());

        FloatVector.fromArray(
                SPECIES, new float[] {1.5f, 2.5f, 3.5f, 4.5f, 5.5f, 6.5f, 7.5f, 8.5f}, 0)
            .intoMemorySegment(view, 0, ByteOrder.LITTLE_ENDIAN);
        MemorySegment sliced = second.slice(4, 32);
        float[] out = new float[8];
        FloatVector.fromMemorySegment(SPECIES, sliced, 0, ByteOrder.LITTLE_ENDIAN)
            .intoArray(out, 0);
        assertEquals(2.5f, out[0]);
        assertEquals(8.5f, out[6]);
        // The Vector API store is visible through a fresh view of the same allocation.
        assertEquals(1.5f, second.slice(0, 4).getAtIndex(ValueLayout.JAVA_FLOAT, 0));
        assertEquals(8.5f, second.slice(28, 4).getAtIndex(ValueLayout.JAVA_FLOAT, 0));
      }
    }
  }

  @Test
  void ownerCloseRejectsNewLeasesButExistingLeaseKeepsMemoryAlive() {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      MemoryScope scope = MemoryScope.create("smoke-close", ScopeRole.WORKER);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 256, MemoryPurpose.DATA, governor, scope);
      BufferLease lease = owner.lease();
      MemorySegment handedOut = lease.segment();

      owner.close();
      owner.close();
      assertThrows(IllegalStateException.class, owner::lease);
      assertEquals(256, allocator.getAllocatedMemory());

      handedOut.set(ValueLayout.JAVA_BYTE, 0, (byte) 42);
      assertEquals(42, handedOut.get(ValueLayout.JAVA_BYTE, 0));

      lease.close();
      lease.close();
      assertThrows(IllegalStateException.class, lease::segment);
      assertThrows(IllegalStateException.class, () -> handedOut.get(ValueLayout.JAVA_BYTE, 0));
      assertEquals(0, allocator.getAllocatedMemory());
      scope.close();
    } finally {
      allocator.close();
    }
  }

  @Test
  void arrowMemoryIsReleasedOnlyWhenFinalLeaseCloses() {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      MemoryScope scope = MemoryScope.create("smoke-release", ScopeRole.WORKER);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 512, MemoryPurpose.DATA, governor, scope);
      BufferLease first = owner.lease();
      BufferLease second = owner.lease();
      assertTrue(first.segment().isNative());

      owner.close();
      assertEquals(512, allocator.getAllocatedMemory());
      first.close();
      assertEquals(512, allocator.getAllocatedMemory());
      second.close();
      assertEquals(0, allocator.getAllocatedMemory());
      scope.close();
    } finally {
      allocator.close();
    }
  }

  @Test
  void leaseBoundsAreChecked() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("smoke-bounds", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      try (BufferLease lease = owner.lease()) {
        assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(60, 8));
        assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(-1, 4));
        assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(0, 65));
      }
      // Zero-length allocations are owned normally and hand out empty segments.
      MemoryOwner empty =
          MemoryOwner.allocate(allocator, 0, MemoryPurpose.SCRATCH, governor, scope);
      try (BufferLease emptyLease = empty.lease()) {
        assertEquals(0, emptyLease.segment().byteSize());
      }
    }
  }
}
