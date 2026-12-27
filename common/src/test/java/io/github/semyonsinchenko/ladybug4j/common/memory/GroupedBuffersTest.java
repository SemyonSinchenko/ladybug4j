package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.testing.ArrowForeignViews;
import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Buffer groups: members laid out at 64-byte offsets in one owner, bounded member segments, release
 * and publication of the whole group, and result transfer as one owner.
 */
class GroupedBuffersTest {

  @Test
  void groupOffsetsAlignEveryMemberAndEndAtTheLastMember() {
    long[] offsets = MemorySizes.groupOffsets(36, 2048, 0, 1, 64);
    assertArrayEquals(new long[] {0, 64, 2112, 2112, 2176, 2240}, offsets);
    for (int i = 0; i < offsets.length - 1; i++) {
      assertEquals(0, offsets[i] % MemorySizes.GROUP_MEMBER_ALIGNMENT, "member " + i);
    }
    assertArrayEquals(new long[] {0}, MemorySizes.groupOffsets());
  }

  @Test
  void groupOffsetsRejectNegativeSizesAndOverflow() {
    assertThrows(IllegalArgumentException.class, () -> MemorySizes.groupOffsets(8, -1));
    assertThrows(ArithmeticException.class, () -> MemorySizes.groupOffsets(Long.MAX_VALUE - 8, 1));
  }

  @Test
  void buffersGroupOnlyWhereRoundingCostsAtMostTheAllowance() {
    assertTrue(MemorySizes.groupFits(16_384, 16_384), "two 16 KiB arrays round to 32 KiB exactly");
    assertTrue(MemorySizes.groupFits(1024, 1024, 1024, 1024));
    assertTrue(MemorySizes.groupFits(8, 2), "tiny buffers share an owner within the allowance");
    assertTrue(MemorySizes.groupFits(256, 256, 256), "validity bitmaps of a local state");
    assertTrue(MemorySizes.groupFits(16_384), "a single buffer always fits");
    assertTrue(!MemorySizes.groupFits(16_384, 256), "16 640 bytes would round to 32 KiB");
    assertTrue(!MemorySizes.groupFits(16_384, 16_384, 256), "33 024 bytes would round to 64 KiB");
    assertThrows(IllegalArgumentException.class, () -> MemorySizes.groupFits(8, -1));
  }

  @Test
  void aMemberMustLieInsideItsOwner() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
    try (NativeAllocator allocator = new NativeAllocator()) {
      MemoryOwner owner = MemoryOwner.allocate(allocator, 128, MemoryPurpose.DATA, governor, scope);
      assertThrows(IndexOutOfBoundsException.class, () -> new MemoryOwner.Member(owner, 64, 65));
      assertThrows(IndexOutOfBoundsException.class, () -> new MemoryOwner.Member(owner, -1, 1));
      MemoryOwner other = MemoryOwner.allocate(allocator, 128, MemoryPurpose.DATA, governor, scope);
      MemoryOwner.Member member = new MemoryOwner.Member(owner, 64, 64);
      try (BufferLease foreign = other.lease()) {
        assertThrows(IllegalArgumentException.class, () -> member.segment(foreign));
      }
      other.close();
      owner.close();
      scope.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void aSavedMemberSegmentFailsAfterTheGroupIsReleased(SegmentLifetimeMode mode) {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
    MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
    try (NativeAllocator allocator = new NativeAllocator()) {
      long[] offsets = MemorySizes.groupOffsets(24, 2048);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, offsets[2], MemoryPurpose.DATA, governor, scope);
      MemoryOwner.Member validity = new MemoryOwner.Member(owner, offsets[0], 24);
      MemoryOwner.Member values = new MemoryOwner.Member(owner, offsets[1], 2048);
      BufferLease lease = owner.lease();
      MemorySegment savedValidity = validity.segment(lease);
      MemorySegment savedValues = values.segment(lease);
      savedValues.setAtIndex(ValueLayout.JAVA_LONG, 255, 42L);
      assertEquals(42L, savedValues.getAtIndex(ValueLayout.JAVA_LONG, 255));
      lease.close();
      owner.close();
      ExecutionEnd.release(governor);
      assertEquals(0, governor.metrics().snapshot().currentBytes());
      assertThrows(
          IllegalStateException.class, () -> savedValues.getAtIndex(ValueLayout.JAVA_LONG, 0));
      assertThrows(IllegalStateException.class, () -> savedValidity.get(ValueLayout.JAVA_BYTE, 0));
      scope.close();
    }
  }

  @Test
  void memberAccessIsBoundedAndLeavesTheNeighborUnchanged() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
    try (NativeAllocator allocator = new NativeAllocator()) {
      long[] offsets = MemorySizes.groupOffsets(64, 64);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, offsets[2], MemoryPurpose.DATA, governor, scope);
      MemoryOwner.Member first = new MemoryOwner.Member(owner, offsets[0], 64);
      MemoryOwner.Member second = new MemoryOwner.Member(owner, offsets[1], 64);
      try (BufferLease lease = owner.lease()) {
        MemorySegment a = first.segment(lease);
        MemorySegment b = second.segment(lease);
        b.fill((byte) 7);
        assertThrows(
            IndexOutOfBoundsException.class, () -> a.set(ValueLayout.JAVA_BYTE, 64, (byte) 1));
        assertThrows(IndexOutOfBoundsException.class, () -> a.get(ValueLayout.JAVA_BYTE, 64));
        for (long i = 0; i < 64; i++) {
          assertEquals(7, b.get(ValueLayout.JAVA_BYTE, i), "neighbor byte " + i);
        }
      }
      owner.close();
      scope.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void ownerCountersReconcileWithGroupedAndUngroupedBuffers(SegmentLifetimeMode mode) {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
    MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
    MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
    MemoryScope worker = query.createChild("worker", ScopeRole.WORKER);
    try (NativeAllocator allocator = new NativeAllocator()) {
      for (int batch = 0; batch < 8; batch++) {
        long[] offsets = MemorySizes.groupOffsets(40, 1024, 1024);
        MemoryOwner group =
            MemoryOwner.allocate(allocator, offsets[3], MemoryPurpose.DATA, governor, worker);
        MemoryOwner single =
            MemoryOwner.allocate(allocator, 256, MemoryPurpose.DATA, governor, worker);
        try (BufferLease lease = group.lease();
            BufferLease retained = lease.retain();
            BufferLease singleLease = single.lease()) {
          for (int m = 0; m < 3; m++) {
            new MemoryOwner.Member(group, offsets[m], offsets[m + 1] - offsets[m])
                .segment(m % 2 == 0 ? lease : retained)
                .fill((byte) m);
          }
          singleLease.segment().fill((byte) 9);
        }
        group.close();
        single.close();
      }
      long[] offsets = MemorySizes.groupOffsets(8, 8);
      MemoryScope resultSource = query.createChild("sink", ScopeRole.SINK);
      // A result outlives its execution, so in region mode it is allocated outside the region.
      MemoryGovernor resultGovernor =
          ExecutionEnd.regionMode(mode)
              ? new MemoryGovernor(Long.MAX_VALUE, metrics, SegmentLifetimeMode.OWNER)
              : governor;
      MemoryOwner kept =
          MemoryOwner.allocate(
              allocator, offsets[2], MemoryPurpose.DATA, resultGovernor, resultSource);
      List<BufferLease> moved = resultSource.transferToResult(result);
      worker.close();
      query.close();
      for (BufferLease lease : moved) {
        lease.close();
      }
      result.close();
      assertTrue(kept.isClosed());
      ExecutionEnd.release(governor);
    }
    MemoryMetrics.Snapshot snapshot = metrics.snapshot();
    assertEquals(17, snapshot.ownersAllocated());
    assertEquals(snapshot.ownersAllocated(), snapshot.ownersReleased());
    assertEquals(snapshot.leasesRetained(), snapshot.leasesReleased());
    assertEquals(snapshot.arenasCreated(), snapshot.arenasClosed());
    assertEquals(0, snapshot.arenasOutstanding());
    assertEquals(0, snapshot.currentBytes());
  }

  @Test
  void aPublishedMemberKeepsTheGroupAliveUntilTheExportIsReleased() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
    try (NativeAllocator allocator = new NativeAllocator();
        RootAllocator exports = new RootAllocator(Long.MAX_VALUE)) {
      long[] offsets = MemorySizes.groupOffsets(24, 2048);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, offsets[2], MemoryPurpose.DATA, governor, scope);
      MemoryOwner.Member validity = new MemoryOwner.Member(owner, offsets[0], 24);
      MemoryOwner.Member values = new MemoryOwner.Member(owner, offsets[1], 2048);
      try (BufferLease lease = owner.lease()) {
        validity.segment(lease).fill((byte) 0x55);
        MemorySegment segment = values.segment(lease);
        for (long i = 0; i < 256; i++) {
          segment.setAtIndex(ValueLayout.JAVA_LONG, i, i * 11);
        }
      }
      long groupBytes = governor.metrics().snapshot().currentBytes();
      PublicationRetain retain = owner.retainForPublication();
      AtomicInteger released = new AtomicInteger();
      ArrowBuf view = ArrowForeignViews.view(values, retain, exports, released::incrementAndGet);
      owner.close();
      scope.close();
      assertEquals(2048, view.capacity());
      for (long i = 0; i < 256; i++) {
        assertEquals(i * 11, view.getLong(i * 8), "exported value " + i);
      }
      assertEquals(groupBytes, governor.metrics().snapshot().currentBytes(), "group accounted");
      view.close();
      assertEquals(1, released.get());
      retain.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
      MemoryScope otherScope = MemoryScope.create("other", ScopeRole.QUERY);
      MemoryOwner other =
          MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, otherScope);
      PublicationRetain foreign = other.retainForPublication();
      assertThrows(
          IllegalArgumentException.class,
          () -> ArrowForeignViews.view(values, foreign, exports, () -> {}));
      foreign.close();
      other.close();
      otherScope.close();
    }
  }

  @Test
  void resultTransferMovesTheWholeGroup() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    MemoryScope query = MemoryScope.create("query", ScopeRole.QUERY);
    MemoryScope sink = query.createChild("sink", ScopeRole.SINK);
    MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
    try (NativeAllocator allocator = new NativeAllocator()) {
      long[] offsets = MemorySizes.groupOffsets(16, 16);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, offsets[2], MemoryPurpose.DATA, governor, sink);
      MemoryOwner.Member first = new MemoryOwner.Member(owner, offsets[0], 16);
      MemoryOwner.Member second = new MemoryOwner.Member(owner, offsets[1], 16);
      try (BufferLease lease = owner.lease()) {
        first.segment(lease).fill((byte) 1);
        second.segment(lease).fill((byte) 2);
      }
      List<BufferLease> moved = sink.transferToResult(result);
      assertEquals(1, moved.size(), "one owner for the whole group");
      query.close();
      BufferLease resultLease = moved.get(0);
      assertEquals(1, first.segment(resultLease).get(ValueLayout.JAVA_BYTE, 15));
      assertEquals(2, second.segment(resultLease).get(ValueLayout.JAVA_BYTE, 0));
      assertTrue(governor.metrics().snapshot().currentBytes() > 0);
      resultLease.close();
      result.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }
}
