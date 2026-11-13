package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The admission and rollback contract the review hardening pinned: reservation covers the complete
 * rounded target, and every allocation, adoption, and lease path rolls itself back transactionally
 * when scope registration fails, so no path can leak bytes or accounting.
 */
class MemoryTransactionTest {

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void roundedOverheadCannotExceedTheHardLimit(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(3, metrics, mode);
      // A 3-byte request rounds to a 4-byte target; admission reserves the rounded target, so the
      // reservation is denied and no state changes.
      IllegalStateException denied =
          assertThrows(
              IllegalStateException.class,
              () ->
                  MemoryOwner.allocate(
                      allocator,
                      3,
                      MemoryPurpose.DATA,
                      governor,
                      MemoryScope.create("p", ScopeRole.WORKER)));
      assertTrue(denied.getMessage().contains("memory limit denied"));
      assertEquals(0, metrics.snapshot().currentBytes());
      assertEquals(0, metrics.snapshot().reservedBytes());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void allocationIntoAClosedScopeRollsEverythingBack(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
      MemoryScope scope = MemoryScope.create("closed", ScopeRole.WORKER);
      scope.close();
      assertThrows(
          IllegalStateException.class,
          () -> MemoryOwner.allocate(allocator, 8, MemoryPurpose.DATA, governor, scope));
      ExecutionEnd.release(governor);
      assertEquals(0, allocator.getAllocatedMemory(), "the buffer rolled back");
      assertEquals(0, metrics.snapshot().currentBytes(), "the reservation rolled back");
      assertEquals(0, metrics.snapshot().ownersAllocated());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void adoptionIntoAClosedScopeClosesTheCallerBufferAndRollsBack(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
      MemoryScope scope = MemoryScope.create("closed", ScopeRole.WORKER);
      scope.close();
      ArrowBuf adopted = allocator.buffer(16);
      assertThrows(
          IllegalStateException.class,
          () -> MemoryOwner.adopt(adopted, MemoryPurpose.DATA, governor, scope));
      assertEquals(0, allocator.getAllocatedMemory(), "the adopted buffer closed transactionally");
      assertEquals(0, metrics.snapshot().currentBytes());
      assertEquals(0, metrics.snapshot().ownersAllocated());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void leaseRegistrationFailureRollsTheRetainBack(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
      MemoryScope ownerScope = MemoryScope.create("owner", ScopeRole.WORKER);
      MemoryScope deadScope = MemoryScope.create("dead", ScopeRole.WORKER);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 8, MemoryPurpose.DATA, governor, ownerScope);
      deadScope.close();
      assertThrows(IllegalStateException.class, () -> owner.lease(deadScope));
      assertEquals(0, owner.activeLeases(), "the retain rolled back");
      owner.close();
      ExecutionEnd.release(governor);
      assertEquals(0, allocator.getAllocatedMemory(), "no reference outlives the owner");
      assertEquals(0, metrics.snapshot().currentBytes());
      assertEquals(metrics.snapshot().leasesRetained(), metrics.snapshot().leasesReleased());
    }
  }
}
