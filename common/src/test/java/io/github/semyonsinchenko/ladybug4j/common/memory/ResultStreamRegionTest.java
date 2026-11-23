package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The result-stream region lifetime mode (change 135.20): members are zeroed bounded slices that
 * can be published, a released member only marks its slice closed, one arena per epoch closes once
 * before its chunks are freed, the retention cap rolls epochs and a retired epoch closes with its
 * last member, the size and limit fallbacks are counted, and open members at the end are a leak.
 */
class ResultStreamRegionTest {

  private static final long CHUNK = 64L << 10;
  private static final ResultStreamRegion.Settings SMALL =
      new ResultStreamRegion.Settings(CHUNK, 1L << 30);

  @Test
  void membersAreZeroedBoundedSlicesThatNeverOverlap() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SMALL);
      MemoryScope scope = MemoryScope.create("result", ScopeRole.RESULT);
      List<MemoryOwner> owners = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        MemoryOwner owner =
            MemoryOwner.allocate(allocator, 1000, MemoryPurpose.DATA, governor, scope);
        assertTrue(owner.isRegionMember());
        try (BufferLease lease = owner.lease()) {
          MemorySegment bytes = lease.segment();
          assertEquals(1024, bytes.byteSize());
          for (long b = 0; b < bytes.byteSize(); b++) {
            assertEquals(0, bytes.get(ValueLayout.JAVA_BYTE, b));
          }
          bytes.fill((byte) (i + 1));
          assertThrows(
              IndexOutOfBoundsException.class, () -> bytes.get(ValueLayout.JAVA_BYTE, 1024));
        }
        owners.add(owner);
      }
      for (int i = 0; i < owners.size(); i++) {
        try (BufferLease lease = owners.get(i).lease()) {
          MemorySegment bytes = lease.segment();
          for (long b = 0; b < bytes.byteSize(); b++) {
            assertEquals(i + 1, bytes.get(ValueLayout.JAVA_BYTE, b), "member " + i);
          }
        }
        owners.get(i).close();
      }
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void aPublishedMemberViewsExactlyItsRangeAndKeepsItsEpochOpen() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        RootAllocator exportAllocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope scope = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryOwner first = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      MemoryOwner second = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      long secondAddress;
      try (BufferLease lease = second.lease()) {
        lease.segment().set(ValueLayout.JAVA_LONG_UNALIGNED, 8, 0x1122334455667788L);
        secondAddress = lease.segment().address();
      }
      PublicationRetain retain = second.retainForPublication();
      assertEquals(64, retain.buffer().capacity(), "the retain covers only the member");
      assertEquals(secondAddress, retain.addressForDiagnostics());
      int[] released = new int[1];
      ArrowBuf view = retain.exportView(exportAllocator, 8, 8, () -> released[0]++);
      assertEquals(0x1122334455667788L, view.getLong(0));
      assertThrows(
          IndexOutOfBoundsException.class,
          () -> retain.exportView(exportAllocator, 60, 8, () -> {}));
      first.close();
      second.close();
      assertEquals(1, metrics.arenasCreated());
      assertEquals(0, metrics.arenasClosed(), "the retain keeps its member open");
      assertEquals(0x1122334455667788L, view.getLong(0), "readable after the owner closed");
      view.close();
      assertEquals(1, released[0]);
      retain.close();
      assertEquals(0, governor.resultRegion().openMemberBytes());
      scope.close();
      governor.close();
      assertEquals(1, metrics.arenasClosed());
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, exportAllocator.getAllocatedMemory());
    }
  }

  @Test
  void manyBatchesShareOneArenaThatClosesOnceAtTheEnd() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope scope = MemoryScope.create("result", ScopeRole.RESULT);
      for (int batch = 0; batch < 200; batch++) {
        MemoryOwner values =
            MemoryOwner.allocate(allocator, 2048, MemoryPurpose.DATA, governor, scope);
        MemoryOwner grown =
            MemoryOwner.allocateGrown(allocator, 4096, MemoryPurpose.DATA, governor, scope);
        PublicationRetain retain = values.retainForPublication();
        values.close();
        grown.close();
        retain.close();
      }
      assertEquals(1, metrics.arenasCreated());
      assertEquals(0, metrics.arenasClosed(), "released batches only mark their slices closed");
      assertEquals(200 * (2048 + 4096), metrics.regionSnapshot().closedUnreleasedBytes());
      long reserved = governor.outstandingBytes();
      assertTrue(reserved >= 200 * (2048 + 4096), "the slices stay reserved: " + reserved);
      scope.close();
      governor.close();
      assertEquals(1, metrics.arenasClosed());
      assertEquals(0, metrics.regionSnapshot().closedUnreleasedBytes());
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void aStreamsChunksDoubleFromASmallFirstChunk() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, SMALL);
      MemoryScope scope = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryOwner one = MemoryOwner.allocate(allocator, 512, MemoryPurpose.DATA, governor, scope);
      assertEquals(
          ResultStreamRegion.FIRST_CHUNK_BYTES,
          governor.outstandingBytes(),
          "a one-row result reserves one small chunk, not a whole region chunk");
      List<MemoryOwner> owners = new ArrayList<>(List.of(one));
      for (int i = 0; i < 40; i++) {
        owners.add(MemoryOwner.allocate(allocator, 2048, MemoryPurpose.DATA, governor, scope));
      }
      // 4, 8, 16, 32 KiB, then 64 KiB chunks.
      assertEquals(4 + 8 + 16 + 32 + 64L << 10, governor.outstandingBytes());
      assertEquals(1, metrics.arenasCreated(), "every chunk shares the stream's one arena");
      for (MemoryOwner owner : owners) {
        owner.close();
      }
      scope.close();
      governor.close();
      assertEquals(1, metrics.arenasClosed());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void savedSegmentsReadUntilTheRegionClosesAndFailAfter() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SMALL);
      MemoryScope scope = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      MemorySegment saved;
      try (BufferLease lease = owner.lease()) {
        saved = lease.segment();
        saved.set(ValueLayout.JAVA_LONG, 0, 42L);
      }
      PublicationRetain retain = owner.retainForPublication();
      owner.close();
      retain.close();
      assertEquals(42L, saved.get(ValueLayout.JAVA_LONG, 0), "the slice is never handed out again");
      assertThrows(IllegalStateException.class, owner::lease);
      assertThrows(IllegalStateException.class, owner::retainForPublication);
      scope.close();
      governor.close();
      assertThrows(IllegalStateException.class, () -> saved.get(ValueLayout.JAVA_LONG, 0));
      assertThrows(
          IllegalStateException.class,
          () -> MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope));
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void theRetentionCapRollsEpochsAndARetiredEpochClosesWithItsLastMember() {
    ResultStreamRegion.Settings capped = new ResultStreamRegion.Settings(CHUNK, 2 * CHUNK);
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, capped);
      ResultStreamRegion region = governor.resultRegion();
      MemoryScope scope = MemoryScope.create("result", ScopeRole.RESULT);
      // The consumer keeps the first batch while it releases the rest.
      MemoryOwner kept = MemoryOwner.allocate(allocator, 1024, MemoryPurpose.DATA, governor, scope);
      MemorySegment keptSegment;
      try (BufferLease lease = kept.lease()) {
        keptSegment = lease.segment();
        keptSegment.set(ValueLayout.JAVA_LONG, 0, 7L);
      }
      for (int i = 0; i < 4; i++) {
        MemoryOwner.allocate(allocator, 32L << 10, MemoryPurpose.DATA, governor, scope).close();
      }
      assertEquals(1, region.openEpochs());
      assertEquals(1, metrics.arenasCreated());
      long highWater = metrics.regionSnapshot().closedUnreleasedBytes();
      assertTrue(highWater >= 2 * CHUNK, "the epoch reached its cap: " + highWater);
      // The next allocation retires the first epoch; the kept member keeps it open.
      MemoryOwner next = MemoryOwner.allocate(allocator, 1024, MemoryPurpose.DATA, governor, scope);
      assertEquals(2, region.openEpochs());
      assertEquals(2, metrics.arenasCreated());
      assertEquals(0, metrics.arenasClosed());
      assertEquals(7L, keptSegment.get(ValueLayout.JAVA_LONG, 0));
      long before = governor.outstandingBytes();
      kept.close();
      assertEquals(1, region.openEpochs(), "the retired epoch closed with its last member");
      assertEquals(1, metrics.arenasClosed());
      assertThrows(IllegalStateException.class, () -> keptSegment.get(ValueLayout.JAVA_LONG, 0));
      assertTrue(governor.outstandingBytes() < before, "the retired epoch returned its bytes");
      assertEquals(0, metrics.regionSnapshot().closedUnreleasedBytes());
      next.close();
      scope.close();
      governor.close();
      assertEquals(2, metrics.arenasClosed());
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, allocator.getAllocatedMemory());
      List<MemoryStatus.ArenaCount> census = governor.holder().manager().status().arenas();
      assertEquals(1, opened(census, ArenaReason.RESULT_STREAM_REGION), census.toString());
      assertEquals(1, opened(census, ArenaReason.RESULT_RETENTION_CAP), census.toString());
    }
  }

  @Test
  void anEmptyRetiredEpochClosesAtOnce() {
    ResultStreamRegion.Settings capped = new ResultStreamRegion.Settings(CHUNK, CHUNK);
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, capped);
      MemoryScope scope = MemoryScope.create("result", ScopeRole.RESULT);
      for (int i = 0; i < 10; i++) {
        MemoryOwner.allocate(allocator, CHUNK - 64, MemoryPurpose.DATA, governor, scope).close();
        MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope).close();
      }
      // Every epoch reaches the cap after two members; the next allocation closes it at once.
      assertEquals(1, governor.resultRegion().openEpochs());
      assertTrue(metrics.arenasCreated() >= 5, "epochs: " + metrics.arenasCreated());
      assertEquals(metrics.arenasCreated() - 1, metrics.arenasClosed());
      assertTrue(governor.outstandingBytes() <= 2 * CHUNK, "at most one epoch stays reserved");
      scope.close();
      governor.close();
      assertEquals(metrics.arenasCreated(), metrics.arenasClosed());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void requestsAtTheCapAndChunksOverTheLimitUseOwnerArenas() {
    ResultStreamRegion.Settings capped = new ResultStreamRegion.Settings(CHUNK, 4 * CHUNK);
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, capped);
      MemoryScope scope = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryOwner large =
          MemoryOwner.allocate(allocator, 4 * CHUNK, MemoryPurpose.DATA, governor, scope);
      assertFalse(large.isRegionMember());
      assertEquals(1, metrics.regionSnapshot().fallbacks(RegionFallback.SIZE));
      MemoryOwner big =
          MemoryOwner.allocate(allocator, 2 * CHUNK, MemoryPurpose.DATA, governor, scope);
      assertTrue(big.isRegionMember(), "a request above one chunk gets a chunk of its own");
      PublicationRetain largeRetain = large.retainForPublication();
      large.close();
      largeRetain.close();
      big.close();
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());

      MemoryMetrics limited = new MemoryMetrics();
      // The first chunk (4 KiB) does not fit the 2 KiB limit; the 1 KiB request alone does.
      MemoryGovernor small = new MemoryGovernor(2L << 10, limited, capped);
      MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 1024, MemoryPurpose.DATA, small, result);
      assertFalse(owner.isRegionMember());
      assertEquals(1, limited.regionSnapshot().fallbacks(RegionFallback.LIMIT));
      assertEquals(0, small.resultRegion().openEpochs(), "a denied chunk opens no epoch");
      owner.close();
      result.close();
      small.close();
      assertEquals(0, small.outstandingBytes());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void membersCannotBeTransferredToAnotherResult() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SMALL);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      IllegalStateException failure =
          assertThrows(IllegalStateException.class, () -> scope.transferToResult(result));
      assertTrue(
          failure.getMessage().contains("result-stream region member"), failure.getMessage());
      scope.close();
      result.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void openMembersAtTheEndLeaveTheRegionAccountedAsLeaked() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SMALL);
      MemoryScope scope = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      PublicationRetain retain = owner.retainForPublication();
      owner.close();
      IllegalStateException leak = assertThrows(IllegalStateException.class, governor::close);
      assertTrue(leak.getMessage().contains("64 bytes of open members"), leak.getMessage());
      long first = ResultStreamRegion.FIRST_CHUNK_BYTES;
      assertEquals(first, allocator.getAllocatedMemory(), "a leaked region is never freed");
      assertEquals(first, governor.outstandingBytes());
      // A late release, then a later close, releases the region.
      retain.close();
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, governor.outstandingBytes());
    }
  }

  /**
   * Arrow release callbacks close publication retains from arbitrary threads, in any order, while
   * the producer still allocates: every slice is released exactly once and the bytes reconcile.
   */
  @Test
  @Timeout(60)
  void releasesFromForeignThreadsRaceAllocationAndReconcile() throws Exception {
    ResultStreamRegion.Settings capped = new ResultStreamRegion.Settings(CHUNK, 4 * CHUNK);
    int releasers = 4;
    int batches = 2_000;
    Object end = new Object();
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, capped);
      MemoryScope scope = MemoryScope.create("result", ScopeRole.RESULT);
      BlockingQueue<Object> published = new LinkedBlockingQueue<>();
      ExecutorService pool = Executors.newFixedThreadPool(releasers);
      List<Future<Integer>> futures = new ArrayList<>();
      try {
        for (int r = 0; r < releasers; r++) {
          futures.add(
              pool.submit(
                  () -> {
                    int closed = 0;
                    while (true) {
                      Object next = published.poll(30, TimeUnit.SECONDS);
                      if (next == null || next == end) {
                        return closed;
                      }
                      ((PublicationRetain) next).close();
                      closed++;
                    }
                  }));
        }
        for (int b = 0; b < batches; b++) {
          MemoryOwner owner =
              MemoryOwner.allocate(
                  allocator, 512 + (b % 7) * 512, MemoryPurpose.DATA, governor, scope);
          PublicationRetain retain = owner.retainForPublication();
          owner.close();
          published.add(retain);
        }
        for (int r = 0; r < releasers; r++) {
          published.add(end);
        }
        int closed = 0;
        for (Future<Integer> future : futures) {
          closed += future.get(30, TimeUnit.SECONDS);
        }
        assertEquals(batches, closed);
      } finally {
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "releasers must join");
      }
      assertEquals(0, governor.resultRegion().openMemberBytes());
      scope.close();
      governor.close();
      MemoryMetrics.Snapshot snapshot = metrics.snapshot();
      assertEquals(snapshot.arenasCreated(), snapshot.arenasClosed());
      assertTrue(snapshot.arenasCreated() < batches / 10, "epochs, not batches: " + snapshot);
      assertEquals(snapshot.ownersAllocated(), snapshot.ownersReleased());
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  private static long opened(List<MemoryStatus.ArenaCount> census, ArenaReason reason) {
    long opened = 0;
    for (MemoryStatus.ArenaCount count : census) {
      if (count.reason() == reason) {
        opened += count.opened();
      }
    }
    return opened;
  }
}
