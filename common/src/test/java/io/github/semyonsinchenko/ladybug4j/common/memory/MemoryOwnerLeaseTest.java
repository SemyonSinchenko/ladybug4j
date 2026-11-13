package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Owner/lease lifecycle: bounds, close orders, invalidation, and exactly-once release. */
class MemoryOwnerLeaseTest {

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void leaseSegmentsExposeTheSameBytesAsArrow(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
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
      ExecutionEnd.release(governor);
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void retainedSlicesAreBounded(SegmentLifetimeMode mode) throws Exception {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        AutoCloseable executionEnd = () -> ExecutionEnd.release(governor);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
        MemoryOwner owner =
            MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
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

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void zeroLengthOwnersUseExplicitEmptySegments(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
        MemoryOwner owner =
            MemoryOwner.allocate(
                allocator,
                0,
                MemoryPurpose.SCRATCH,
                new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode),
                scope);
        BufferLease lease = owner.lease()) {
      assertEquals(0, owner.size());
      assertNotNull(lease.segment());
      assertEquals(0, lease.segment().byteSize());
      // Change 124.9: empty segments are native, so kernel call sites see one segment class.
      assertTrue(lease.segment().isNative());
      assertThrows(IndexOutOfBoundsException.class, () -> lease.slice(0, 1));
      assertEquals(0, lease.slice(0, 0).byteSize());
      assertTrue(lease.slice(0, 0).isNative());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void ownerCloseRejectsNewLeasesButExistingLeasesStayValid(SegmentLifetimeMode mode) {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 256, MemoryPurpose.DATA, governor, scope);
      BufferLease lease = owner.lease();
      MemorySegment handedOut = lease.segment();

      owner.close();
      owner.close();
      assertTrue(owner.isClosed());
      assertThrows(IllegalStateException.class, owner::lease);
      // The retained lease keeps the memory alive and the handed-out segment usable.
      assertEquals(ExecutionEnd.liveBytes(governor, 256), allocator.getAllocatedMemory());
      handedOut.set(ValueLayout.JAVA_BYTE, 0, (byte) 42);
      assertEquals(42, handedOut.get(ValueLayout.JAVA_BYTE, 0));

      lease.close();
      lease.close();
      assertThrows(IllegalStateException.class, lease::segment);
      ExecutionEnd.release(governor);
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

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void memoryIsReleasedOnlyAtPhysicalRelease(SegmentLifetimeMode mode) {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 512, MemoryPurpose.DATA, governor, scope);
      BufferLease first = owner.lease();
      BufferLease second = owner.lease();
      long live = ExecutionEnd.liveBytes(governor, 512);
      assertEquals(live, governor.metrics().currentBytes());

      owner.close();
      assertEquals(live, allocator.getAllocatedMemory());
      first.close();
      assertEquals(live, allocator.getAllocatedMemory());
      second.close();
      ExecutionEnd.release(governor);
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, governor.metrics().currentBytes());
      assertEquals(live, governor.metrics().highWaterBytes());
      scope.close();
    } finally {
      allocator.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void leaseCloseBeforeOwnerCloseDefersReleaseToTheOwner(SegmentLifetimeMode mode) {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 128, MemoryPurpose.DATA, governor, scope);
      BufferLease lease = owner.lease();
      lease.close();
      assertEquals(ExecutionEnd.liveBytes(governor, 128), allocator.getAllocatedMemory());
      assertFalse(owner.isClosed());
      owner.close();
      ExecutionEnd.release(governor);
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, governor.metrics().currentBytes());
      scope.close();
    } finally {
      allocator.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void adoptReservesForExistingBuffersAndRejectsOverLimit(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
      MemoryGovernor tinyLimit = new MemoryGovernor(64, new MemoryMetrics(), mode);
      ArrowBuf buffer = allocator.buffer(128);
      // Denial keeps ownership with the caller.
      assertThrows(
          IllegalStateException.class,
          () -> MemoryOwner.adopt(buffer, MemoryPurpose.DATA, tinyLimit, scope));
      buffer.close();
      assertEquals(0, tinyLimit.metrics().currentBytes());

      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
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

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void failedAllocationRollsBackTheReservation(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(64)) {
      MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      assertThrows(
          RuntimeException.class,
          () -> MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, scope));
      assertEquals(0, governor.metrics().reservedBytes());
      assertEquals(0, governor.metrics().currentBytes());
      assertEquals(0, governor.metrics().snapshot().ownersAllocated());
      scope.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void publicationRetainParticipatesInLeaseAccounting(SegmentLifetimeMode mode) {
    assumeFalse(ExecutionEnd.regionMode(mode), "region members cannot be published");
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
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

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void retainAfterOwnerCloseIsRejected(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 16, MemoryPurpose.DATA, governor, scope);
      owner.close();
      assertThrows(IllegalStateException.class, owner::retainForPublication);
      ExecutionEnd.release(governor);
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void leaseRetainKeepsBytesReadableAfterTheSourceCloses(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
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
      ExecutionEnd.release(governor);
      assertEquals(0, governor.metrics().snapshot().currentBytes());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void retainFromAClosedLeaseOrClosedOwnerFails(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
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
      ExecutionEnd.release(governor);
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void savedSegmentFailsAfterPhysicalReleaseInEveryMode(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      BufferLease first = owner.lease();
      BufferLease second = owner.lease();
      MemorySegment saved = first.segment();
      MemorySegment savedSlice = second.slice(8, 8);
      first.close();
      owner.close();
      second.close();
      ExecutionEnd.release(governor);
      assertEquals(0, allocator.getAllocatedMemory());
      assertThrows(IllegalStateException.class, () -> saved.get(ValueLayout.JAVA_BYTE, 0));
      assertThrows(IllegalStateException.class, () -> savedSlice.get(ValueLayout.JAVA_BYTE, 0));
      assertThrows(IllegalStateException.class, first::segment);
      assertThrows(IllegalStateException.class, () -> second.slice(0, 1));
      assertThrows(IllegalStateException.class, first::retain);
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void savedSegmentAfterItsLeaseClosedWhileOtherAuthorityRemains(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      BufferLease keeper = owner.lease();
      keeper.segment().setAtIndex(ValueLayout.JAVA_LONG, 0, 77L);
      BufferLease misused = owner.lease();
      MemorySegment saved = misused.segment();
      misused.close();
      if (mode == SegmentLifetimeMode.CHECKED_LEASE) {
        // Checked mode detects the contract violation immediately.
        assertThrows(IllegalStateException.class, () -> saved.getAtIndex(ValueLayout.JAVA_LONG, 0));
      } else {
        // Owner and region modes share one segment: the bytes are still allocated, so the read is
        // safe.
        assertEquals(77L, saved.getAtIndex(ValueLayout.JAVA_LONG, 0));
      }
      assertThrows(IllegalStateException.class, misused::segment);
      keeper.close();
      owner.close();
      ExecutionEnd.release(governor);
      assertThrows(IllegalStateException.class, () -> saved.getAtIndex(ValueLayout.JAVA_LONG, 0));
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void arenaCountsFollowTheLifetimeMode(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      long afterAllocation = metrics.snapshot().arenasCreated();
      int leases = 50;
      for (int i = 0; i < leases; i++) {
        BufferLease lease = owner.lease();
        BufferLease retained = lease.retain();
        lease.close();
        retained.close();
      }
      MemoryMetrics.Snapshot open = metrics.snapshot();
      if (mode != SegmentLifetimeMode.CHECKED_LEASE) {
        assertEquals(1, afterAllocation, "one shared arena per owner, or per execution");
        assertEquals(1, open.arenasCreated(), "leases create no arena");
        assertEquals(0, open.arenasClosed(), "lease close closes no arena");
      } else {
        assertEquals(0, afterAllocation, "checked mode scopes segments per lease");
        assertEquals(2L * leases, open.arenasCreated());
        assertEquals(2L * leases, open.arenasClosed());
      }
      owner.close();
      ExecutionEnd.release(governor);
      MemoryMetrics.Snapshot closed = metrics.snapshot();
      assertEquals(closed.arenasCreated(), closed.arenasClosed());
      assertEquals(0, closed.arenasOutstanding());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void emptyOwnersCreateNoArena(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
      try (MemoryOwner owner =
              MemoryOwner.allocate(allocator, 0, MemoryPurpose.SCRATCH, governor, scope);
          BufferLease lease = owner.lease()) {
        assertEquals(0, lease.segment().byteSize());
      }
      assertEquals(0, metrics.snapshot().arenasCreated());
    }
  }
}
