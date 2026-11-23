package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The database-wide arena census: every shared-arena open and close of an owner, a checked lease,
 * or an execution region counts once under its governor's holder kind, its reason, and the owner's
 * purpose, and the census agrees with every governor's own arena counters.
 */
@Timeout(60)
class ArenaCensusTest {

  private static final ExecutionRegion.Settings SMALL =
      new ExecutionRegion.Settings(64L << 10, 256L << 10, 1L << 30);

  private static MemoryManager manager() {
    return new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(5));
  }

  private static MemoryStatus.ArenaCount count(
      MemoryManager memory, String kind, ArenaReason reason, MemoryPurpose purpose) {
    for (MemoryStatus.ArenaCount count : memory.status().arenas()) {
      if (count.holderKind().equals(kind)
          && count.reason() == reason
          && count.purpose() == purpose) {
        return count;
      }
    }
    return null;
  }

  @Test
  void holderKindDropsTheTrailingIdentifier() {
    assertEquals("query", ArenaCensus.holderKind("query 12"));
    assertEquals("result", ArenaCensus.holderKind("result 7"));
    assertEquals("query-result", ArenaCensus.holderKind("query-result-7"));
    assertEquals("retained chunks", ArenaCensus.holderKind("retained chunks 3"));
    assertEquals("page cache", ArenaCensus.holderKind("page cache"));
    assertEquals("42", ArenaCensus.holderKind("42"));
  }

  @Test
  void regionMembersShareOneArenaAndExclusionsCountByReason() {
    MemoryManager memory = manager();
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      for (int execution = 1; execution <= 3; execution++) {
        MemoryMetrics metrics = new MemoryMetrics();
        MemoryGovernor governor =
            MemoryGovernor.child(
                memory,
                MemoryPool.EXECUTION,
                "query " + execution,
                1L << 30,
                0,
                metrics,
                SegmentLifetimeMode.EXECUTION_REGION,
                SMALL);
        MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
        for (int member = 0; member < 4; member++) {
          MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, scope).close();
        }
        MemoryOwner.allocate(allocator, 1L << 20, MemoryPurpose.SCRATCH, governor, scope).close();
        MemoryOwner.allocateGrown(allocator, 48L << 10, MemoryPurpose.OFFSET, governor, scope)
            .close();
        ArrowBuf adopted = allocator.buffer(128);
        MemoryOwner.adopt(adopted, MemoryPurpose.VALIDITY, governor, scope).close();
        scope.close();
        governor.close();
        // Change 135.20: the grown buffer is a region member.
        assertEquals(3, metrics.arenasClosed(), "region, size, and adopted arenas");
      }
      MemoryStatus status = memory.status();
      assertEquals(9, status.arenasClosed());
      assertCount(memory, "query", ArenaReason.EXECUTION_REGION, null, 3);
      assertCount(memory, "query", ArenaReason.REGION_SIZE, MemoryPurpose.SCRATCH, 3);
      assertCount(memory, "query", ArenaReason.ADOPTED, MemoryPurpose.VALIDITY, 3);
      for (MemoryStatus.ArenaCount count : status.arenas()) {
        assertEquals(MemoryPool.EXECUTION, count.pool());
        assertEquals(count.opened(), count.closed(), count.toString());
      }
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void ownerArenasCountWhenTheLastAuthorityCloses() {
    // An owner-mode governor as production uses for database pools; client results use the
    // result-stream region (change 135.20).
    MemoryManager memory = manager();
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor =
          MemoryGovernor.child(
              memory, MemoryPool.DERIVED, "rebuilt indexes 9", 1L << 30, 0, new MemoryMetrics());
      MemoryScope scope = MemoryScope.create("derived", ScopeRole.POOL);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, scope);
      BufferLease lease = owner.lease();
      owner.close();
      MemoryStatus.ArenaCount open =
          count(memory, "rebuilt indexes", ArenaReason.OWNER, MemoryPurpose.DATA);
      assertEquals(1, open.opened());
      assertEquals(0, open.closed(), "the lease keeps the owner arena open");
      lease.close();
      assertCount(memory, "rebuilt indexes", ArenaReason.OWNER, MemoryPurpose.DATA, 1);
      MemoryOwner.allocateGrown(allocator, 8192, MemoryPurpose.DATA, governor, scope).close();
      assertCount(memory, "rebuilt indexes", ArenaReason.OWNER_GROWN, MemoryPurpose.DATA, 1);
      for (MemoryStatus.ArenaCount count : memory.status().arenas()) {
        assertEquals(MemoryPool.DERIVED, count.pool());
      }
      scope.close();
      governor.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void checkedLeasesCountOneArenaPerLease() {
    MemoryManager memory = manager();
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor =
          MemoryGovernor.child(
              memory,
              MemoryPool.EXECUTION,
              "checked 1",
              1L << 30,
              0,
              metrics,
              SegmentLifetimeMode.CHECKED_LEASE,
              null);
      MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 4096, MemoryPurpose.SELECTION, governor, scope);
      for (int i = 0; i < 5; i++) {
        owner.lease().close();
      }
      owner.close();
      scope.close();
      governor.close();
      assertCount(memory, "checked", ArenaReason.CHECKED_LEASE, MemoryPurpose.SELECTION, 5);
      assertEquals(metrics.arenasClosed(), memory.status().arenasClosed());
      assertTrue(memory.status().arenas().size() == 1, memory.status().arenas().toString());
    }
  }

  @Test
  void entriesAreSortedAndOnlyNonZero() {
    MemoryManager memory = manager();
    assertEquals(List.of(), memory.status().arenas());
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      for (MemoryPool pool : new MemoryPool[] {MemoryPool.DERIVED, MemoryPool.EXECUTION}) {
        MemoryGovernor governor =
            MemoryGovernor.child(memory, pool, "kind 1", 1L << 30, 0, new MemoryMetrics());
        MemoryScope scope = MemoryScope.create("scope", ScopeRole.QUERY);
        MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope).close();
        scope.close();
        governor.close();
      }
      List<MemoryStatus.ArenaCount> arenas = memory.status().arenas();
      assertEquals(2, arenas.size());
      assertEquals(MemoryPool.EXECUTION, arenas.get(0).pool());
      assertEquals(MemoryPool.DERIVED, arenas.get(1).pool());
    }
  }

  private static void assertCount(
      MemoryManager memory, String kind, ArenaReason reason, MemoryPurpose purpose, long closes) {
    MemoryStatus.ArenaCount count = count(memory, kind, reason, purpose);
    assertTrue(count != null, kind + "/" + reason + "/" + purpose + " in " + memory.status());
    assertEquals(closes, count.opened(), count.toString());
    assertEquals(closes, count.closed(), count.toString());
  }
}
