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
 * The execution-region lifetime mode: bounded zeroed slices that are never handed out twice, one
 * arena per execution closed before the chunks are freed, the exclusions and cap with their
 * fallback counters, the export guard, and balances that return to zero at execution end.
 */
class ExecutionRegionTest {

  private static final long CHUNK = 64L << 10;
  private static final ExecutionRegion.Settings SMALL =
      new ExecutionRegion.Settings(CHUNK, 256L << 10, 1L << 30, 1L << 30);

  /**
   * Members are zeroed when handed out, not when their chunk is drawn, so memory a closed region
   * dirtied and the allocator hands to the next region still reads as zero in every new member, and
   * bytes after a member are not touched by its zeroing.
   */
  @Test
  void everyMemberReadsZeroAfterAnEarlierRegionDirtiedTheMemory() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      for (int round = 0; round < 3; round++) {
        MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SMALL);
        MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
        for (int member = 0; member < 8; member++) {
          MemoryOwner owner =
              MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, scope);
          try (BufferLease lease = owner.lease()) {
            MemorySegment bytes = lease.segment();
            for (long i = 0; i < bytes.byteSize(); i++) {
              assertEquals(0, bytes.get(ValueLayout.JAVA_BYTE, i), "round " + round + " byte " + i);
            }
            bytes.fill((byte) 0x5A);
          }
        }
        scope.close();
        governor.close();
      }
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void slicesAreBoundedAndNeighboursUnchanged() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner first = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      MemoryOwner second = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      assertTrue(first.isRegionMember());
      try (BufferLease a = first.lease();
          BufferLease b = second.lease()) {
        MemorySegment left = a.segment();
        MemorySegment right = b.segment();
        assertEquals(64, left.byteSize());
        assertEquals(
            0,
            (right.address() - left.address()) % ExecutionRegion.SLICE_ALIGNMENT,
            "64-byte offsets");
        right.fill((byte) 7);
        assertThrows(IndexOutOfBoundsException.class, () -> left.get(ValueLayout.JAVA_BYTE, 64));
        assertThrows(
            IndexOutOfBoundsException.class, () -> left.set(ValueLayout.JAVA_BYTE, 64, (byte) 1));
        assertThrows(IndexOutOfBoundsException.class, () -> a.slice(60, 8));
        for (long i = 0; i < 64; i++) {
          assertEquals(7, right.get(ValueLayout.JAVA_BYTE, i));
        }
      }
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void savedSegmentReadsUntilExecutionEndAndFailsAfter() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      MemorySegment saved;
      try (BufferLease lease = owner.lease()) {
        saved = lease.segment();
        saved.set(ValueLayout.JAVA_LONG, 0, 42L);
      }
      owner.close();
      // Closed, but its bytes stay allocated and never reused until the execution ends.
      assertEquals(42L, saved.get(ValueLayout.JAVA_LONG, 0));
      assertEquals(64, governor.metrics().regionSnapshot().closedUnreleasedBytes());
      assertEquals(CHUNK, allocator.getAllocatedMemory());
      scope.close();
      governor.close();
      assertThrows(IllegalStateException.class, () -> saved.get(ValueLayout.JAVA_LONG, 0));
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void savedSegmentReadsWhileAnotherLeaseRemains() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      BufferLease keeper = owner.lease();
      MemorySegment saved;
      try (BufferLease lease = owner.lease()) {
        saved = lease.segment();
        saved.set(ValueLayout.JAVA_INT, 0, 9);
      }
      owner.close();
      assertEquals(9, saved.get(ValueLayout.JAVA_INT, 0));
      assertEquals(0, governor.metrics().regionSnapshot().closedUnreleasedBytes());
      keeper.close();
      assertEquals(64, governor.metrics().regionSnapshot().closedUnreleasedBytes());
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void noSliceIsHandedOutTwiceAndMembersReadAsFresh() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      List<long[]> ranges = new ArrayList<>();
      for (int i = 0; i < 300; i++) {
        long bytes = 64L << (i % 6);
        MemoryOwner owner =
            MemoryOwner.allocate(allocator, bytes, MemoryPurpose.DATA, governor, scope);
        try (BufferLease lease = owner.lease()) {
          MemorySegment segment = lease.segment();
          for (long b = 0; b < segment.byteSize(); b++) {
            assertEquals(0, segment.get(ValueLayout.JAVA_BYTE, b), "fresh slice reads zero");
          }
          segment.fill((byte) 0x5A);
          ranges.add(new long[] {segment.address(), segment.address() + segment.byteSize()});
        }
        owner.close();
      }
      ranges.sort((x, y) -> Long.compare(x[0], y[0]));
      for (int i = 1; i < ranges.size(); i++) {
        assertTrue(ranges.get(i - 1)[1] <= ranges.get(i)[0], "slices never overlap");
      }
      MemoryMetrics.RegionSnapshot region = governor.metrics().regionSnapshot();
      assertTrue(region.chunks() > 1, "the workload must span several chunks");
      assertEquals(region.chunks() * CHUNK, region.bytes());
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void oneArenaPerExecutionAndCountersReconcile() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope worker = scope.createChild("worker", ScopeRole.WORKER);
      WorkerMemoryCredit credit = worker.createWorkerCredit(governor);
      for (int i = 0; i < 80; i++) {
        MemoryOwner owner =
            MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, credit, worker);
        owner.lease().close();
        owner.close();
      }
      assertEquals(1, metrics.snapshot().arenasCreated());
      assertEquals(0, metrics.snapshot().arenasClosed());
      scope.close();
      governor.close();
      MemoryMetrics.Snapshot snapshot = metrics.snapshot();
      MemoryMetrics.RegionSnapshot region = metrics.regionSnapshot();
      assertEquals(1, snapshot.arenasCreated());
      assertEquals(1, snapshot.arenasClosed());
      assertEquals(80, snapshot.ownersAllocated());
      assertEquals(80, snapshot.ownersReleased());
      assertEquals(snapshot.leasesRetained(), snapshot.leasesReleased());
      assertEquals(0, snapshot.currentBytes());
      assertEquals(0, snapshot.reservedBytes());
      assertEquals(0, snapshot.creditBytes());
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, region.closedUnreleasedBytes());
      assertEquals(80 * 4096, region.closedUnreleasedHighWaterBytes());
      for (RegionFallback reason : RegionFallback.values()) {
        assertEquals(0, region.fallbacks(reason));
      }
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void largeBuffersUseOwnerArenasAndReleaseAtOnceWhileLargeGrowthStaysInTheRegion() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner large =
          MemoryOwner.allocate(
              allocator, SMALL.sizeThresholdBytes(), MemoryPurpose.DATA, governor, scope);
      // A grown replacement stays in the region at any size below the cap.
      MemoryOwner grown =
          MemoryOwner.allocateGrown(
              allocator, SMALL.sizeThresholdBytes(), MemoryPurpose.DATA, governor, scope);
      assertFalse(large.isRegionMember());
      assertTrue(grown.isRegionMember());
      assertEquals(2, metrics.snapshot().arenasCreated(), "the size fallback and the region");
      large.close();
      grown.close();
      assertEquals(
          SMALL.sizeThresholdBytes(),
          allocator.getAllocatedMemory(),
          "owner-arena bytes are released at once; the grown buffer's chunk stays");
      assertEquals(SMALL.sizeThresholdBytes(), metrics.regionSnapshot().closedUnreleasedBytes());
      assertEquals(1, metrics.regionSnapshot().fallbacks(RegionFallback.SIZE));
      assertEquals(0, metrics.regionSnapshot().fallbacks(RegionFallback.CAP));
      scope.close();
      governor.close();
      assertEquals(2, metrics.snapshot().arenasClosed());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void aGrownBufferThatWouldPassTheCapUsesAnOwnerArena() {
    ExecutionRegion.Settings capped =
        new ExecutionRegion.Settings(CHUNK, 256L << 10, 2 * CHUNK, 2 * CHUNK);
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, capped);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner first =
          MemoryOwner.allocateGrown(allocator, CHUNK, MemoryPurpose.DATA, governor, scope);
      assertTrue(first.isRegionMember(), "closed bytes plus the replacement fit the cap");
      first.close();
      MemoryOwner second =
          MemoryOwner.allocateGrown(allocator, 2 * CHUNK, MemoryPurpose.DATA, governor, scope);
      assertFalse(second.isRegionMember(), "the replaced bytes would pass the cap");
      assertEquals(1, metrics.regionSnapshot().fallbacks(RegionFallback.CAP));
      second.close();
      assertTrue(
          metrics.regionSnapshot().closedUnreleasedHighWaterBytes() <= capped.capBytes(),
          "growth never pins more than the cap");
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void grownBuffersBelowTheCapAreRegionMembers() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      long half = CHUNK / 2;
      MemoryOwner small =
          MemoryOwner.allocateGrown(allocator, 128, MemoryPurpose.DATA, governor, scope);
      MemoryOwner justBelow =
          MemoryOwner.allocateGrown(allocator, half / 2, MemoryPurpose.DATA, governor, scope);
      assertTrue(small.isRegionMember());
      assertTrue(justBelow.isRegionMember());
      assertEquals(0, metrics.regionSnapshot().fallbacks(RegionFallback.CAP));
      small.close();
      justBelow.close();
      assertEquals(
          128 + half / 2,
          metrics.regionSnapshot().closedUnreleasedBytes(),
          "small grown buffers stay reserved until the execution ends");
      scope.close();
      governor.close();
      assertEquals(1, metrics.snapshot().arenasClosed(), "only the region arena closes");
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void requestsAboveOneChunkGetAChunkOfTheirOwn() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner small = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      MemoryOwner big =
          MemoryOwner.allocate(allocator, 2 * CHUNK, MemoryPurpose.DATA, governor, scope);
      MemoryOwner next = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      assertTrue(big.isRegionMember());
      assertEquals(2 * CHUNK, big.size());
      assertEquals(2, metrics.regionSnapshot().chunks(), "the small members share one chunk");
      assertEquals(3 * CHUNK, metrics.regionSnapshot().bytes());
      small.close();
      big.close();
      next.close();
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void capBoundsClosedButUnreleasedBytes() {
    long cap = 8L << 10;
    ExecutionRegion.Settings capped = new ExecutionRegion.Settings(CHUNK, 256L << 10, cap, cap);
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, capped);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      int regionMembers = 0;
      for (int i = 0; i < 100; i++) {
        MemoryOwner owner =
            MemoryOwner.allocate(allocator, 1024, MemoryPurpose.DATA, governor, scope);
        if (owner.isRegionMember()) {
          regionMembers++;
        }
        owner.close();
      }
      MemoryMetrics.RegionSnapshot region = metrics.regionSnapshot();
      assertEquals(cap / 1024, regionMembers);
      assertEquals(100 - regionMembers, region.fallbacks(RegionFallback.CAP));
      assertTrue(region.closedUnreleasedHighWaterBytes() <= cap + CHUNK);
      assertEquals(CHUNK, allocator.getAllocatedMemory(), "fallback bytes are released at once");
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, metrics.regionSnapshot().closedUnreleasedBytes());
    }
  }

  @Test
  void membersOpenWhenTheCapIsReachedCannotCarryRetentionPastIt() {
    long cap = 8L << 10;
    ExecutionRegion.Settings capped = new ExecutionRegion.Settings(CHUNK, 256L << 10, cap, cap);
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, capped);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner[] open = new MemoryOwner[100];
      int regionMembers = 0;
      for (int i = 0; i < open.length; i++) {
        open[i] = MemoryOwner.allocate(allocator, 1024, MemoryPurpose.DATA, governor, scope);
        if (open[i].isRegionMember()) {
          regionMembers++;
        }
      }
      MemoryOwner grown =
          MemoryOwner.allocateGrown(allocator, 1024, MemoryPurpose.DATA, governor, scope);
      assertFalse(grown.isRegionMember(), "open members count against the cap");
      grown.close();
      for (MemoryOwner owner : open) {
        owner.close();
      }
      MemoryMetrics.RegionSnapshot region = metrics.regionSnapshot();
      assertEquals(cap / 1024, regionMembers);
      assertEquals(open.length - regionMembers + 1, region.fallbacks(RegionFallback.CAP));
      assertEquals(cap, region.closedUnreleasedHighWaterBytes());
      assertEquals(CHUNK, allocator.getAllocatedMemory(), "fallback bytes are released at once");
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void aChunkOverTheLimitFallsBackToAnOwnerThatFits() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(32L << 10, metrics, SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 1024, MemoryPurpose.DATA, governor, scope);
      assertFalse(owner.isRegionMember());
      assertEquals(1, metrics.regionSnapshot().fallbacks(RegionFallback.LIMIT));
      assertEquals(0, metrics.regionSnapshot().chunks());
      assertThrows(
          MemoryLimitExceededException.class,
          () -> MemoryOwner.allocate(allocator, 64L << 10, MemoryPurpose.DATA, governor, scope));
      owner.close();
      scope.close();
      governor.close();
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void regionMembersCannotBePublishedOrTransferred() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      long wrappers = metrics.snapshot().arrowWrappers();
      assertThrows(IllegalStateException.class, owner::retainForPublication);
      try (BufferLease lease = owner.lease()) {
        assertThrows(IllegalStateException.class, lease::retainForPublication);
        assertEquals(1, owner.activeLeases(), "a refused publication takes no authority");
      }
      assertThrows(IllegalStateException.class, () -> scope.transferToResult(result));
      assertEquals(0, result.registeredLeases(), "nothing moved");
      assertEquals(1, scope.registeredOwners());
      assertEquals(wrappers, metrics.snapshot().arrowWrappers());
      scope.close();
      result.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void openMembersAtExecutionEndLeaveTheRegionAccountedAsLeaked() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      BufferLease lease = owner.lease();
      MemorySegment segment = lease.segment();
      assertThrows(IllegalStateException.class, governor::close);
      segment.set(ValueLayout.JAVA_LONG, 0, 5L);
      assertEquals(CHUNK, allocator.getAllocatedMemory(), "a leaked region is never freed");
      assertEquals(CHUNK, governor.outstandingBytes());
      // Once the abandoned work finally ends, a later close releases the region.
      lease.close();
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, governor.outstandingBytes());
    }
  }

  @Test
  @Timeout(60)
  void concurrentWorkersAllocateFromTheirOwnChunksAndCancellationReturnsToZero() throws Exception {
    int workers = 4;
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
      ExecutorService pool = Executors.newFixedThreadPool(workers);
      CountDownLatch started = new CountDownLatch(workers);
      List<Future<Long>> futures = new ArrayList<>();
      try {
        for (int w = 0; w < workers; w++) {
          MemoryScope scope = query.createChild("worker " + w, ScopeRole.WORKER);
          WorkerMemoryCredit credit = scope.createWorkerCredit(governor);
          futures.add(
              pool.submit(
                  () -> {
                    started.countDown();
                    long sum = 0;
                    List<MemoryOwner> live = new ArrayList<>();
                    while (!Thread.currentThread().isInterrupted()) {
                      MemoryOwner owner =
                          MemoryOwner.allocate(
                              allocator, 256, MemoryPurpose.DATA, governor, credit, scope);
                      try (BufferLease lease = owner.lease()) {
                        MemorySegment segment = lease.segment();
                        segment.set(ValueLayout.JAVA_LONG, 0, 1L);
                        sum += segment.get(ValueLayout.JAVA_LONG, 0);
                      }
                      live.add(owner);
                      if (live.size() == 16) {
                        live.removeFirst().close();
                      }
                      if (sum > 50_000) {
                        break;
                      }
                    }
                    // Cancelled or done: live owners are left for the scope to close.
                    return sum;
                  }));
        }
        assertTrue(started.await(30, TimeUnit.SECONDS));
      } finally {
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "workers must join");
      }
      for (Future<Long> future : futures) {
        future.get(1, TimeUnit.SECONDS);
      }
      query.close();
      governor.close();
      MemoryMetrics.Snapshot snapshot = metrics.snapshot();
      assertEquals(1, snapshot.arenasCreated());
      assertEquals(1, snapshot.arenasClosed());
      assertEquals(snapshot.ownersAllocated(), snapshot.ownersReleased());
      assertEquals(0, snapshot.currentBytes());
      assertEquals(0, snapshot.reservedBytes());
      assertEquals(0, snapshot.creditBytes());
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, metrics.regionSnapshot().closedUnreleasedBytes());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }
}
