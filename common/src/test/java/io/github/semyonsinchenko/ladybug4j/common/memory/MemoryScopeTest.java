package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Hierarchical scopes, reverse-order cleanup, leak diagnostics, and result transfer. */
class MemoryScopeTest {

  private final List<MemoryGovernor> governors = new ArrayList<>();

  private MemoryGovernor governor(MemoryMetrics metrics, SegmentLifetimeMode mode) {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
    governors.add(governor);
    return governor;
  }

  /** Ends every execution created so far; releases bytes only in the execution-region mode. */
  private void endExecutions() {
    for (MemoryGovernor governor : governors) {
      ExecutionEnd.release(governor);
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void normalCloseIsQuietAndIdempotent(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor(metrics, mode), scope);
      try (BufferLease lease = owner.lease()) {
        lease.segment().setAtIndex(ValueLayout.JAVA_INT, 0, 7);
      }
      scope.close();
      scope.close();
      assertTrue(scope.isClosed());
      endExecutions();
      assertEquals(0, allocator.getAllocatedMemory());
      assertThrows(IllegalStateException.class, () -> scope.createChild("late", ScopeRole.WORKER));
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void childrenCloseInReverseRegistrationOrderAndParentsCleanUp(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryScope parent = MemoryScope.create("parent", ScopeRole.QUERY);
      MemoryScope first = parent.createChild("first", ScopeRole.WORKER);
      MemoryScope second = parent.createChild("second", ScopeRole.WORKER);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 32, MemoryPurpose.DATA, governor(metrics, mode), parent);
      MemoryOwner childOwner =
          MemoryOwner.allocate(allocator, 32, MemoryPurpose.DATA, governor(metrics, mode), second);
      // A child already closed stays closed and is not closed twice by the parent.
      first.close();
      parent.close();
      assertTrue(first.isClosed());
      assertTrue(second.isClosed());
      assertTrue(owner.isClosed());
      assertTrue(childOwner.isClosed());
      endExecutions();
      assertEquals(0, allocator.getAllocatedMemory());
      // Idempotent parent close stays quiet even with children already closed.
      parent.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void escapedLeasesAreReportedWithAllocationAndScopeIdentityAfterCleanup(
      SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryScope scope = MemoryScope.create("leaky", ScopeRole.WORKER);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor(metrics, mode), scope);
      BufferLease escaped = owner.lease();
      BufferLease closed = owner.lease();
      closed.close();

      MemoryLeakException leak = assertThrows(MemoryLeakException.class, scope::close);
      assertEquals("leaky", leak.scopeName());
      assertEquals(1, leak.allocationIds().size());
      assertEquals(owner.allocationId(), leak.allocationIds().get(0));
      assertTrue(leak.getMessage().contains("leaky"));
      assertTrue(leak.getMessage().contains(String.valueOf(owner.allocationId())));
      // Cleanup precedes the report: the scope closed the escaped lease, so no native byte
      // outlives the scope even though the lease holder never closed it.
      assertTrue(owner.isClosed());
      assertTrue(escaped.isClosed());
      endExecutions();
      assertEquals(0, allocator.getAllocatedMemory());
      // Close is idempotent: the leak is reported once.
      scope.close();
      escaped.close();
      endExecutions();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void resultScopesDoNotReportHandoffLeakDiagnostics(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor(metrics, mode), result);
      BufferLease retained = owner.lease();
      // A result scope closing with an outstanding lease reports no leak.
      result.close();
      assertTrue(owner.isClosed());
      retained.close();
      endExecutions();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void childFailureBecomesRootCauseAndSiblingLeakDiagnosticsAreSuppressed(
      SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryScope parent = MemoryScope.create("parent", ScopeRole.QUERY);
      MemoryScope child = parent.createChild("child", ScopeRole.WORKER);
      MemoryOwner childOwner =
          MemoryOwner.allocate(allocator, 32, MemoryPurpose.DATA, governor(metrics, mode), child);
      BufferLease childLeak = childOwner.lease();
      MemoryScope parentScopeOwnerHolder = parent;
      MemoryOwner parentOwner =
          MemoryOwner.allocate(
              allocator, 32, MemoryPurpose.DATA, governor(metrics, mode), parentScopeOwnerHolder);
      BufferLease parentLeak = parentOwner.lease();

      RuntimeException failure = assertThrows(RuntimeException.class, parent::close);
      // The child's failure is the root cause; the parent's own leak diagnostic is suppressed.
      assertTrue(failure instanceof MemoryLeakException, "root failure is preserved");
      assertEquals("child", ((MemoryLeakException) failure).scopeName());
      boolean suppressedLeak =
          java.util.Arrays.stream(failure.getSuppressed())
              .anyMatch(s -> s instanceof MemoryLeakException);
      assertTrue(suppressedLeak, "the parent leak diagnostic must be attached");
      assertTrue(childOwner.isClosed());
      assertTrue(parentOwner.isClosed());
      childLeak.close();
      parentLeak.close();
      endExecutions();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void closedChildrenLeaveTheirParentAndTheRestStillCloseWithIt() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryScope parent = MemoryScope.create("operator", ScopeRole.QUERY);
      MemoryScope kept = null;
      MemoryOwner keptOwner = null;
      for (int i = 0; i < 10_000; i++) {
        MemoryScope run = parent.createChild("run-" + i, ScopeRole.SINK);
        if (i == 5_000) {
          kept = run;
          keptOwner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, run);
        } else {
          run.close();
        }
      }
      assertEquals(List.of(kept), parent.children(), "only the open child stays registered");
      parent.close();
      assertTrue(kept.isClosed());
      assertTrue(keptOwner.isClosed());
      assertEquals(0, allocator.getAllocatedMemory());
      governor.close();
    }
  }

  @Test
  void transferRequiresAResultScope() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope worker = MemoryScope.create("worker", ScopeRole.WORKER);
      assertThrows(IllegalArgumentException.class, () -> query.transferToResult(worker));
      query.close();
      worker.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void transferredBuffersStayReadableUntilResultClose(SegmentLifetimeMode mode) {
    assumeFalse(ExecutionEnd.regionMode(mode), "region members cannot be transferred to a result");
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryGovernor governor = governor(metrics, mode);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, query);
      try (BufferLease producerLease = owner.lease()) {
        producerLease.segment().setAtIndex(ValueLayout.JAVA_LONG, 0, 0xABL);
      }
      java.util.List<BufferLease> resultRetains = query.transferToResult(result);
      assertEquals(1, resultRetains.size());
      assertEquals(result, owner.scope());

      // Query-scope cleanup cannot invalidate the completed handoff.
      query.close();
      try (BufferLease resultLease = owner.lease()) {
        assertEquals(0xABL, resultLease.segment().getAtIndex(ValueLayout.JAVA_LONG, 0));
      }
      // The result holder closes its retains, then the result scope releases the owners.
      for (BufferLease retain : resultRetains) {
        retain.close();
      }
      result.close();
      endExecutions();
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, metrics.currentBytes());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void midTransferFailureRollsBackRetainsAndKeepsQueryResponsibility(SegmentLifetimeMode mode) {
    assumeFalse(ExecutionEnd.regionMode(mode), "region members cannot be transferred to a result");
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryGovernor governor = governor(metrics, mode);
      MemoryOwner good = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, query);
      MemoryOwner other = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, query);
      // The injection: the result scope closes before the transfer registers anything, so the
      // first result retain fails at registration and the transaction must roll back.
      result.close();

      assertThrows(IllegalStateException.class, () -> query.transferToResult(result));
      assertEquals(0, result.registeredLeases(), "created result retains rolled back");
      assertEquals(0, result.registeredOwners());
      // Query responsibility is intact: both owners still belong to the query scope and stay open.
      assertEquals(query, good.scope());
      assertEquals(query, other.scope());
      assertFalse(good.isClosed());
      assertFalse(other.isClosed());
      query.close();
      assertTrue(good.isClosed());
      assertTrue(other.isClosed());
      endExecutions();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void closedOwnersLeaveTheScopeAndNeverBlockATransfer(SegmentLifetimeMode mode) {
    assumeFalse(ExecutionEnd.regionMode(mode), "region members cannot be transferred to a result");
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryGovernor governor = governor(metrics, mode);
      MemoryOwner transferred =
          MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, query);
      MemoryOwner closed = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, query);
      closed.close();
      // A closed owner unregisters from its scope: it is no longer the scope's responsibility and
      // cannot block a transfer of the remaining live owners.
      assertEquals(1, query.registeredOwners());

      java.util.List<BufferLease> retains = query.transferToResult(result);
      assertEquals(1, retains.size());
      assertEquals(result, transferred.scope());
      assertEquals(1, result.registeredOwners());
      for (BufferLease retain : retains) {
        retain.close();
      }
      query.close();
      result.close();
      endExecutions();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void resultScopeCloseRacingTheTransferStaysTransactional(SegmentLifetimeMode mode)
      throws Exception {
    assumeFalse(ExecutionEnd.regionMode(mode), "region members cannot be transferred to a result");
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      for (int round = 0; round < 200; round++) {
        MemoryGovernor governor = governor(new MemoryMetrics(), mode);
        MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
        MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
        MemoryOwner owner =
            MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, query);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
          java.util.concurrent.Future<java.util.List<BufferLease>> transfer =
              executor.submit(() -> query.transferToResult(result));
          java.util.concurrent.Future<?> closer = executor.submit(result::close);
          closer.get(10, TimeUnit.SECONDS);
          java.util.List<BufferLease> retains = null;
          try {
            retains = transfer.get(10, TimeUnit.SECONDS);
          } catch (ExecutionException expected) {
            // The close won the race: the transfer failed transactionally and the query kept
            // full responsibility for an open owner.
            assertTrue(expected.getCause() instanceof IllegalStateException);
            assertEquals(query, owner.scope());
            assertFalse(owner.isClosed());
            assertEquals(1, query.registeredOwners());
          }
          if (retains != null) {
            // The racing RESULT-scope close may already have closed the moved owner's root
            // reference; the holder's retains remain the readable authority either way.
            for (BufferLease retain : retains) {
              assertEquals(64, retain.size());
              retain.segment().setAtIndex(ValueLayout.JAVA_LONG, 0, 7L);
              retain.close();
            }
          }
        } finally {
          executor.shutdownNow();
          assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
          query.close();
          result.close();
        }
        endExecutions();
        assertEquals(0, allocator.getAllocatedMemory(), "round " + round);
      }
    }
  }

  @Test
  void aScopeCannotTransferIntoItself() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
      assertThrows(IllegalArgumentException.class, () -> result.transferToResult(result));
      result.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void aPublicationRetainIsClosedExactlyOnceAndCountsTowardTheOwnersAuthority(
      SegmentLifetimeMode mode) {
    assumeFalse(ExecutionEnd.regionMode(mode), "region members cannot be published");
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor(metrics, mode), scope);
      PublicationRetain retain = owner.retainForPublication();
      assertEquals(1, owner.activeLeases());
      // Owner close defers physical release while the retain is open.
      owner.close();
      assertEquals(64L, metrics.currentBytes());
      retain.close();
      retain.close();
      assertEquals(0, owner.activeLeases());
      assertEquals(0L, metrics.currentBytes());
      scope.close();
      endExecutions();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  /**
   * Correctness of slot-based unregistration at scale. The constant-time bound itself is checked
   * structurally by {@link ResidentSlotsTest#removalLooksOnlyAtTheGivenSlot()}; here every lease
   * must hold its own dense slot, which is what lets the scope unregister it without a search.
   */
  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(60)
  void fiftyThousandLeasesUnregisterInRandomOrder(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryScope scope = MemoryScope.create("many", ScopeRole.WORKER);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor(metrics, mode), scope);
      List<BufferLease> leases = new ArrayList<>();
      for (int i = 0; i < 50_000; i++) {
        leases.add(owner.lease());
      }
      assertEquals(50_000, scope.registeredLeases());
      boolean[] slotTaken = new boolean[50_000];
      for (BufferLease lease : leases) {
        int slot = lease.scopeSlot;
        assertTrue(slot >= 0 && slot < 50_000, "lease slot out of the dense range: " + slot);
        assertFalse(slotTaken[slot], "two leases share slot " + slot);
        slotTaken[slot] = true;
      }
      Collections.shuffle(leases, new Random(50_000));
      for (BufferLease lease : leases) {
        lease.close();
      }
      assertEquals(0, scope.registeredLeases());
      assertEquals(1, scope.registeredOwners());
      scope.close();
      endExecutions();
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, metrics.snapshot().arenasOutstanding());
    }
  }
}
