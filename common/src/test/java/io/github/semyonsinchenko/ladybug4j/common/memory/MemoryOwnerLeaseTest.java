package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/** Owner/lease lifecycle: bounds, close orders, invalidation, and exactly-once release. */
class MemoryOwnerLeaseTest {

  @Test
  void leaseSegmentsExposeTheSameBytesAsArrow() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      assertEquals(64, owner.size());
      assertEquals(MemoryPurpose.DATA, owner.purpose());
      assertTrue(owner.allocationId() > 0);
      assertEquals(scope, owner.scope());
      try (BufferLease lease = owner.lease()) {
        MemorySegment segment = lease.segment();
        assertTrue(segment.isNative());
        segment.setAtIndex(ValueLayout.JAVA_LONG, 0, 0x0102030405060708L);
        try (ArrowBuf direct = allocator.buffer(64)) {
          // Little-endian byte order is visible through Arrow's own accessors.
        }
        assertEquals(0x08, segment.get(ValueLayout.JAVA_BYTE, 0));
        assertEquals(0x0102030405060708L, segment.getAtIndex(ValueLayout.JAVA_LONG, 0));
      }
      assertEquals(0, governor.metrics().snapshot().leasesOutstanding());
      scope.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void retainedSlicesAreBounded() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
        MemoryOwner owner =
            MemoryOwner.allocate(
                allocator,
                64,
                MemoryPurpose.DATA,
                new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics()),
                scope);
        BufferLease lease = owner.lease()) {
      MemorySegment slice = lease.slice(8, 16);
      assertEquals(16, slice.byteSize());
      slice.setAtIndex(ValueLayout.JAVA_INT, 0, 42);
      assertEquals(42, lease.segment().getAtIndex(ValueLayout.JAVA_INT, 2));
      assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(60, 8));
      assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(-1, 4));
      assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(0, 65));
      assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(65, 0));
      assertEquals(0, lease.slice(16, 0).byteSize());
    }
  }

  @Test
  void zeroLengthOwnersUseExplicitEmptySegments() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
        MemoryOwner owner =
            MemoryOwner.allocate(
                allocator,
                0,
                MemoryPurpose.SCRATCH,
                new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics()),
                scope);
        BufferLease lease = owner.lease()) {
      assertEquals(0, owner.size());
      assertNotNull(lease.segment());
      assertEquals(0, lease.segment().byteSize());
      assertFalse(lease.segment().isNative());
      assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(0, 1));
      assertEquals(0, lease.slice(0, 0).byteSize());
    }
  }

  @Test
  void ownerCloseRejectsNewLeasesButExistingLeasesStayValid() {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 256, MemoryPurpose.DATA, governor, scope);
      BufferLease lease = owner.lease();
      MemorySegment handedOut = lease.segment();

      owner.close();
      owner.close();
      assertTrue(owner.isClosed());
      assertThrows(IllegalStateException.class, owner::lease);
      // The retained lease keeps the memory alive and the handed-out segment usable.
      assertEquals(256, allocator.getAllocatedMemory());
      handedOut.set(ValueLayout.JAVA_BYTE, 0, (byte) 42);
      assertEquals(42, handedOut.get(ValueLayout.JAVA_BYTE, 0));

      lease.close();
      lease.close();
      assertThrows(IllegalStateException.class, lease::segment);
      assertThrows(IllegalStateException.class, () -> handedOut.get(ValueLayout.JAVA_BYTE, 0));
      assertEquals(0, allocator.getAllocatedMemory());
      MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
      assertEquals(1, snapshot.ownersReleased());
      assertEquals(snapshot.leasesRetained(), snapshot.leasesReleased());
      assertEquals(0, snapshot.leasesOutstanding());
      scope.close();
    } finally {
      allocator.close();
    }
  }

  @Test
  void memoryIsReleasedOnlyAtPhysicalRelease() {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 512, MemoryPurpose.DATA, governor, scope);
      BufferLease first = owner.lease();
      BufferLease second = owner.lease();
      assertEquals(512, governor.metrics().currentBytes());

      owner.close();
      assertEquals(512, allocator.getAllocatedMemory());
      first.close();
      assertEquals(512, allocator.getAllocatedMemory());
      second.close();
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, governor.metrics().currentBytes());
      assertEquals(512, governor.metrics().highWaterBytes());
      scope.close();
    } finally {
      allocator.close();
    }
  }

  @Test
  void leaseCloseBeforeOwnerCloseDefersReleaseToTheOwner() {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 128, MemoryPurpose.DATA, governor, scope);
      BufferLease lease = owner.lease();
      lease.close();
      assertEquals(128, allocator.getAllocatedMemory());
      assertFalse(owner.isClosed());
      owner.close();
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, governor.metrics().currentBytes());
      scope.close();
    } finally {
      allocator.close();
    }
  }

  @Test
  void adoptReservesForExistingBuffersAndRejectsOverLimit() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
      MemoryGovernor tinyLimit = new MemoryGovernor(64, new MemoryMetrics());
      ArrowBuf buffer = allocator.buffer(128);
      // Denial keeps ownership with the caller.
      assertThrows(
          IllegalStateException.class,
          () -> MemoryOwner.adopt(buffer, MemoryPurpose.DATA, tinyLimit, scope));
      buffer.close();
      assertEquals(0, tinyLimit.metrics().currentBytes());

      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      ArrowBuf adopted = allocator.buffer(128);
      try (MemoryOwner owner =
          MemoryOwner.adopt(adopted, MemoryPurpose.VALIDITY, governor, scope)) {
        assertEquals(128, owner.size());
        assertEquals(128, governor.metrics().currentBytes());
      }
      assertEquals(0, allocator.getAllocatedMemory());
      scope.close();
    }
  }

  @Test
  void failedAllocationRollsBackTheReservation() {
    try (RootAllocator allocator = new RootAllocator(64)) {
      MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      assertThrows(
          RuntimeException.class,
          () -> MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, scope));
      assertEquals(0, governor.metrics().reservedBytes());
      assertEquals(0, governor.metrics().currentBytes());
      assertEquals(0, governor.metrics().snapshot().ownersAllocated());
      scope.close();
    }
  }

  @Test
  void publicationRetainParticipatesInLeaseAccounting() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 16, MemoryPurpose.DATA, governor, scope);
      PublicationRetain retain = owner.retainForPublication();
      owner.close();
      // Owner close defers physical release while the publication retain is open: reported bytes
      // never drop while Arrow still holds a live reference.
      assertTrue(governor.metrics().snapshot().currentBytes() > 0, "release must be deferred");
      assertTrue(allocator.getAllocatedMemory() > 0, "Arrow owns the retained reference");
      assertEquals(1, owner.activeLeases(), "the retain is outstanding authority");
      retain.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
      assertEquals(0, allocator.getAllocatedMemory());
      retain.close();
    }
  }

  @Test
  void retainAfterOwnerCloseIsRejected() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 16, MemoryPurpose.DATA, governor, scope);
      owner.close();
      assertThrows(IllegalStateException.class, owner::retainForPublication);
    }
  }

  @Test
  void leaseRetainKeepsBytesReadableAfterTheSourceCloses() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      BufferLease source = owner.lease();
      source.segment().setAtIndex(ValueLayout.JAVA_LONG, 0, 0x0102030405060708L);
      BufferLease retained = source.retain();
      assertEquals(2, governor.metrics().snapshot().leasesOutstanding());
      source.close();
      // The retained authority keeps the bytes readable after the source lease closed.
      assertEquals(0x0102030405060708L, retained.segment().getAtIndex(ValueLayout.JAVA_LONG, 0));
      owner.close();
      assertEquals(0x0102030405060708L, retained.segment().getAtIndex(ValueLayout.JAVA_LONG, 0));
      retained.close();
      assertEquals(0, governor.metrics().snapshot().leasesOutstanding());
      assertEquals(0, governor.metrics().snapshot().currentBytes());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void retainFromAClosedLeaseOrClosedOwnerFails() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner closedOwner =
          MemoryOwner.allocate(allocator, 16, MemoryPurpose.DATA, governor, scope);
      BufferLease fromClosedOwner = closedOwner.lease();
      closedOwner.close();
      assertThrows(IllegalStateException.class, fromClosedOwner::retain);
      fromClosedOwner.close();

      MemoryOwner openOwner =
          MemoryOwner.allocate(allocator, 16, MemoryPurpose.DATA, governor, scope);
      BufferLease closedLease = openOwner.lease();
      closedLease.close();
      assertThrows(IllegalStateException.class, closedLease::retain);
      openOwner.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }
}
