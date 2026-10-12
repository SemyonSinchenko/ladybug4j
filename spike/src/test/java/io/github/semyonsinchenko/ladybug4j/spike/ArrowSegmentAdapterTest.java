package io.github.semyonsinchenko.ladybug4j.spike;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.spike.memory.ArrowSegmentAdapter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorSpecies;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/** Arrow/FFM/Vector address, bounds, and retained-lease feasibility checks. */
class ArrowSegmentAdapterTest {

  private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_256;

  @Test
  void oneAddressFromAllocationThroughVectorLoadStore() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      ArrowBuf buffer = allocator.buffer(1024);
      try (ArrowSegmentAdapter owner = ArrowSegmentAdapter.own(buffer);
          ArrowSegmentAdapter.Lease first = owner.lease();
          ArrowSegmentAdapter.Lease second = owner.lease()) {
        MemorySegment view = first.segment();
        assertEquals(view.address(), second.segment().address());

        FloatVector.fromArray(
                SPECIES, new float[] {1.5f, 2.5f, 3.5f, 4.5f, 5.5f, 6.5f, 7.5f, 8.5f}, 0)
            .intoMemorySegment(view, 0, ByteOrder.LITTLE_ENDIAN);
        assertEquals(1.5f, buffer.getFloat(0));
        assertEquals(8.5f, buffer.getFloat(28));

        MemorySegment sliced = second.slice(4, 32);
        float[] out = new float[8];
        FloatVector.fromMemorySegment(SPECIES, sliced, 0, ByteOrder.LITTLE_ENDIAN)
            .intoArray(out, 0);
        assertEquals(2.5f, out[0]);
        assertEquals(8.5f, out[6]);
      }
    }
  }

  @Test
  void ownerCloseRejectsNewLeasesButExistingLeaseKeepsMemoryAlive() {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      ArrowBuf buffer = allocator.buffer(256);
      ArrowSegmentAdapter owner = ArrowSegmentAdapter.own(buffer);
      ArrowSegmentAdapter.Lease lease = owner.lease();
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
    } finally {
      allocator.close();
    }
  }

  @Test
  void arrowMemoryIsReleasedOnlyWhenFinalLeaseCloses() {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      ArrowSegmentAdapter owner = ArrowSegmentAdapter.own(allocator.buffer(512));
      ArrowSegmentAdapter.Lease first = owner.lease();
      ArrowSegmentAdapter.Lease second = owner.lease();
      assertTrue(first.segment().isNative());

      owner.close();
      assertEquals(512, allocator.getAllocatedMemory());
      first.close();
      assertEquals(512, allocator.getAllocatedMemory());
      second.close();
      assertEquals(0, allocator.getAllocatedMemory());
    } finally {
      allocator.close();
    }
  }

  @Test
  void leaseBoundsAreChecked() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      try (ArrowSegmentAdapter owner = ArrowSegmentAdapter.own(allocator.buffer(64));
          ArrowSegmentAdapter.Lease lease = owner.lease()) {
        assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(60, 8));
        assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(-1, 4));
        assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(0, 65));
      }
      ArrowBuf empty = allocator.buffer(0);
      assertThrows(IllegalArgumentException.class, () -> ArrowSegmentAdapter.own(empty));
    }
  }
}
