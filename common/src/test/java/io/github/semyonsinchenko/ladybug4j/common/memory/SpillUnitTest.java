package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Spill units of an execution region: the spillable state of one spill-unit scope shares one arena,
 * a released member's bytes stay reserved until the unit closes, the unit returns everything once
 * its scope closed and its last member is released (before the execution ends), and saved segments
 * fail after that. Covers the size, cap and growth-cap fallbacks, the modes without a region, the
 * export guard, leaks at execution end, and close races.
 */
class SpillUnitTest {

  private static final long CHUNK = 64L << 10;
  private static final long THRESHOLD = 256L << 10;
  private static final ExecutionRegion.Settings SMALL =
      new ExecutionRegion.Settings(CHUNK, THRESHOLD, 1L << 30, 1L << 30);

  private static MemoryScope unitScope(MemoryScope parent) {
    MemoryScope unit = parent.createChild("run", ScopeRole.SINK);
    unit.markSpillUnit();
    return unit;
  }

  @Test
  void membersShareOneArenaAndReturnTheirBytesWhenTheScopeCloses() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope run = unitScope(query);
      List<MemoryOwner> owners = new ArrayList<>();
      for (int i = 0; i < 40; i++) {
        owners.add(
            i % 2 == 0
                ? MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, run)
                : MemoryOwner.allocateGrown(allocator, 8192, MemoryPurpose.DATA, governor, run));
      }
      long bytes = 20 * 4096 + 20 * 8192;
      assertFalse(owners.getFirst().isRegionMember(), "a unit member is not a zeroed slice");
      assertEquals(1, metrics.snapshot().arenasCreated(), "one arena for the unit");
      assertEquals(bytes, governor.outstandingBytes());
      // Growth replaces buffers: the replaced ones stay reserved and allocated in the open unit.
      for (int i = 0; i < 20; i++) {
        owners.get(i).close();
      }
      assertEquals(bytes, governor.outstandingBytes());
      assertEquals(bytes, allocator.getAllocatedMemory());
      assertEquals(10 * 4096 + 10 * 8192, metrics.regionSnapshot().closedUnreleasedBytes());
      assertEquals(0, metrics.snapshot().arenasClosed());

      run.close();

      // Returned before the execution ends, with one arena close.
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, metrics.regionSnapshot().closedUnreleasedBytes());
      assertEquals(1, metrics.snapshot().arenasClosed());
      assertEquals(40, metrics.snapshot().ownersReleased());
      for (RegionFallback reason : RegionFallback.values()) {
        assertEquals(0, metrics.regionSnapshot().fallbacks(reason), reason.name());
      }
      query.close();
      governor.close();
      assertEquals(1, metrics.snapshot().arenasClosed(), "no region chunk was drawn");
    }
  }

  @Test
  void savedSegmentReadsWhileTheUnitIsOpenAndFailsAfterItCloses() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SMALL);
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope run = unitScope(query);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, run);
      MemoryOwner other = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, run);
      MemorySegment saved;
      try (BufferLease lease = owner.lease()) {
        saved = lease.segment();
        saved.set(ValueLayout.JAVA_LONG, 0, 42L);
        assertThrows(
            IndexOutOfBoundsException.class, () -> lease.segment().get(ValueLayout.JAVA_BYTE, 64));
      }
      owner.close();
      // A contract violation the checked-lease mode detects; here the bytes are still allocated.
      assertEquals(42L, saved.get(ValueLayout.JAVA_LONG, 0));
      other.close();
      run.close();
      assertThrows(IllegalStateException.class, () -> saved.get(ValueLayout.JAVA_LONG, 0));
      query.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  @Timeout(30)
  void aLeaseInAnotherScopeKeepsTheUnitUntilItClosesOnAnotherThread() throws Exception {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope reader = query.createChild("reader", ScopeRole.WORKER);
      MemoryScope run = unitScope(query);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, run);
      BufferLease published = owner.lease(reader);
      run.close();
      assertTrue(owner.isClosed());
      assertEquals(4096, governor.outstandingBytes(), "the reader's lease keeps the unit");
      assertEquals(0, metrics.snapshot().arenasClosed());
      published.segment().set(ValueLayout.JAVA_INT, 0, 7);
      ExecutorService executor = Executors.newSingleThreadExecutor();
      try {
        executor.submit(published::close).get(10, TimeUnit.SECONDS);
      } finally {
        executor.shutdownNow();
      }
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(1, metrics.snapshot().arenasClosed());
      query.close();
      governor.close();
    }
  }

  @Test
  void theUnitCapIsAQuarterOfTheLimitWithoutTheRegionCapsFloor() {
    ExecutionRegion.Settings tight = ExecutionRegion.Settings.defaults(28L << 20);
    assertEquals(64L << 20, tight.capBytes());
    assertEquals(7L << 20, tight.unitCapBytes());
    ExecutionRegion.Settings wide = ExecutionRegion.Settings.defaults(4L << 30);
    assertEquals(1L << 30, wide.capBytes());
    assertEquals(1L << 30, wide.unitCapBytes());
  }

  @Test
  void sizeCapAndGrowthCapFallBackToOwnerArenasReleasedAtOnce() {
    // Unit cap 1 MiB under a region cap of 1 GiB: grown members may hold a quarter of it.
    ExecutionRegion.Settings capped =
        new ExecutionRegion.Settings(CHUNK, THRESHOLD, 1L << 30, 1L << 20);
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, capped);
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope run = unitScope(query);
      MemoryOwner large =
          MemoryOwner.allocate(allocator, THRESHOLD, MemoryPurpose.DATA, governor, run);
      assertEquals(1, metrics.regionSnapshot().fallbacks(RegionFallback.SPILLABLE));
      large.close();
      assertEquals(0, governor.outstandingBytes(), "a size fallback returns its bytes at once");

      List<MemoryOwner> grown = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        grown.add(
            MemoryOwner.allocateGrown(allocator, 128L << 10, MemoryPurpose.DATA, governor, run));
      }
      MemoryOwner pastGrowthCap =
          MemoryOwner.allocateGrown(allocator, 128L << 10, MemoryPurpose.DATA, governor, run);
      assertEquals(2, metrics.regionSnapshot().fallbacks(RegionFallback.SPILLABLE));
      pastGrowthCap.close();
      assertEquals(256L << 10, governor.outstandingBytes());

      List<MemoryOwner> first = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        first.add(MemoryOwner.allocate(allocator, 128L << 10, MemoryPurpose.DATA, governor, run));
      }
      MemoryOwner pastCap =
          MemoryOwner.allocate(allocator, 128L << 10, MemoryPurpose.DATA, governor, run);
      assertEquals(3, metrics.regionSnapshot().fallbacks(RegionFallback.SPILLABLE));
      pastCap.close();
      assertEquals(1L << 20, governor.outstandingBytes(), "the unit holds exactly its cap");
      assertEquals(4, metrics.snapshot().arenasCreated(), "three fallbacks and the unit");

      run.close();
      assertEquals(0, governor.outstandingBytes());
      // The caps count units not yet closed only: a new unit starts from zero.
      MemoryScope next = unitScope(query);
      MemoryOwner.allocateGrown(allocator, 128L << 10, MemoryPurpose.DATA, governor, next);
      assertEquals(3, metrics.regionSnapshot().fallbacks(RegionFallback.SPILLABLE));
      query.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(metrics.snapshot().arenasCreated(), metrics.snapshot().arenasClosed());
    }
  }

  @Test
  void spillableScopesOutsideAUnitAndGovernorsWithoutARegionKeepAnArenaPerBuffer() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope spillable = query.createChild("worker", ScopeRole.SINK);
      spillable.markSpillable();
      MemoryScope run = unitScope(query);
      MemoryScope child = run.createChild("child", ScopeRole.SINK);
      assertTrue(child.isSpillable());
      assertFalse(child.isSpillUnit(), "a child is not part of its parent's unit");
      for (MemoryScope scope : List.of(spillable, child)) {
        MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope).close();
      }
      assertEquals(2, metrics.regionSnapshot().fallbacks(RegionFallback.SPILLABLE));
      assertEquals(2, metrics.snapshot().arenasClosed());
      query.close();
      governor.close();

      for (SegmentLifetimeMode mode :
          List.of(SegmentLifetimeMode.OWNER, SegmentLifetimeMode.CHECKED_LEASE)) {
        MemoryMetrics modeMetrics = new MemoryMetrics();
        MemoryGovernor plain = new MemoryGovernor(Long.MAX_VALUE, modeMetrics, mode);
        MemoryScope root = MemoryScope.create("query", ScopeRole.QUERY);
        MemoryScope unit = unitScope(root);
        MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, plain, unit);
        owner.close();
        assertEquals(0, plain.outstandingBytes(), mode + " releases at once");
        root.close();
        plain.close();
      }
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void unitMembersCannotBePublishedOrTransferred() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SMALL);
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryScope run = unitScope(query);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, run);
      IllegalStateException refused =
          assertThrows(IllegalStateException.class, owner::retainForPublication);
      assertTrue(refused.getMessage().contains("spill-unit"), refused.getMessage());
      assertThrows(IllegalStateException.class, () -> run.transferToResult(result));
      assertEquals(1, run.registeredOwners(), "nothing moved");
      query.close();
      result.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void openMembersAtExecutionEndLeaveTheUnitAccountedAsLeaked() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope reader = MemoryScope.create("reader", ScopeRole.WORKER);
      MemoryScope run = unitScope(query);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, run);
      BufferLease escaped = owner.lease(reader);
      query.close();
      assertThrows(IllegalStateException.class, governor::close);
      escaped.segment().set(ValueLayout.JAVA_LONG, 0, 5L);
      assertEquals(4096, allocator.getAllocatedMemory(), "a leaked unit is never freed");
      assertEquals(4096, governor.outstandingBytes());
      escaped.close();
      assertEquals(0, allocator.getAllocatedMemory(), "its last release closes the unit");
      governor.close();
      assertEquals(0, governor.outstandingBytes());
      assertEquals(metrics.snapshot().arenasCreated(), metrics.snapshot().arenasClosed());
      reader.close();
    }
  }

  @Test
  void aUnitWhoseScopeNeverClosedClosesWithItsRegion() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope run = unitScope(query);
      MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, run).close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(1, metrics.snapshot().arenasClosed());
      assertEquals(0, governor.outstandingBytes());
      query.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  @Timeout(60)
  void racingReleasesAndScopeCloseCloseEachUnitOnce() throws Exception {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope readers = query.createChild("readers", ScopeRole.WORKER);
      ExecutorService executor = Executors.newFixedThreadPool(4);
      try {
        for (int round = 0; round < 200; round++) {
          MemoryScope run = unitScope(query);
          List<BufferLease> leases = new ArrayList<>();
          for (int i = 0; i < 4; i++) {
            MemoryOwner owner =
                MemoryOwner.allocate(allocator, 256, MemoryPurpose.DATA, governor, run);
            leases.add(owner.lease(readers));
          }
          CountDownLatch start = new CountDownLatch(1);
          List<Future<?>> closes = new ArrayList<>();
          for (BufferLease lease : leases) {
            closes.add(
                executor.submit(
                    () -> {
                      start.await(10, TimeUnit.SECONDS);
                      lease.close();
                      return null;
                    }));
          }
          closes.add(
              executor.submit(
                  () -> {
                    start.await(10, TimeUnit.SECONDS);
                    run.close();
                    return null;
                  }));
          start.countDown();
          for (Future<?> close : closes) {
            close.get(10, TimeUnit.SECONDS);
          }
          assertEquals(0, governor.outstandingBytes(), "round " + round);
        }
      } finally {
        executor.shutdownNow();
      }
      query.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(200, metrics.snapshot().arenasCreated());
      assertEquals(200, metrics.snapshot().arenasClosed());
    }
  }
}
