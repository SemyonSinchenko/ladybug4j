package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.testing.ArrowForeignViews;
import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * "One allocation per chunk": a hash-table chunk's entry region and the fixed-size buffers of its
 * key and payload columns share one owner; only string bytes own buffers.
 */
class HashTableChunkAllocationTest {

  private MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  private HashTableFixture fixture(int partitionBits, PhysicalTypeId... keys) {
    return new HashTableFixture(
        governor,
        ExecutionOptions.withThreads(1).withHashPartitionBits(partitionBits),
        List.of(keys),
        KeyEquality.GROUPING,
        8,
        HashTable.NO_ROW_LIMIT,
        false);
  }

  private long ownersOutstanding() {
    return governor.metrics().snapshot().ownersOutstanding();
  }

  private static String longString(int i) {
    return "k" + i + "-" + "x".repeat(300);
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void aPartitionOfFixedWidthAndInternalIdKeysHoldsOneOwnerPerChunk(SegmentLifetimeMode mode) {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
    try (HashTableFixture fixture = fixture(0, PhysicalTypeId.INTERNAL_ID, PhysicalTypeId.INT64)) {
      long before = ownersOutstanding();
      // The rows fill two chunks and open a third.
      Object[][] rows = new Object[fixture.rowsOpeningChunk(3)][];
      for (int i = 0; i < rows.length; i++) {
        rows[i] = new Object[] {i % 5 == 0 ? null : new long[] {3, i}, (long) i * 7};
      }
      HashTable.WorkerPartitions worker = fixture.append(0, rows, 0);
      assertEquals(3, worker.chunkCount(0));
      assertEquals(3, ownersOutstanding() - before, "one owner per chunk");
      for (int c = 0; c < 3; c++) {
        assertEquals(0, worker.payloads(0, c).allocatedBytes(), "payload buffers are borrowed");
      }
      // The borrowed buffers hold the appended values.
      long row = 0;
      for (int c = 0; c < 3; c++) {
        RowBuffer payloads = worker.payloads(0, c);
        for (int local = 0; local < worker.chunkRows(0, c); local++, row++) {
          assertEquals(row, payloads.getFixed(local, 0), "chunk " + c + " row " + local);
        }
      }
      worker.close();
      assertEquals(before, ownersOutstanding());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void stringKeysGrowTheirBytesWithoutMovingTheFixedSizeBuffers(SegmentLifetimeMode mode) {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
    try (HashTableFixture fixture = fixture(0, PhysicalTypeId.STRING)) {
      HashTable.WorkerPartitions worker =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      worker.openDirectory(1024);
      long before = ownersOutstanding();
      Object[][] first = new Object[10][];
      for (int i = 0; i < first.length; i++) {
        first[i] = new Object[] {"s" + i};
      }
      long[] handles = fixture.findOrAppend(worker, first, 0);
      RowBuffer keys = worker.keys(handles[0]);
      assertEquals(2, ownersOutstanding() - before, "the chunk and its string bytes");
      MemorySegment offsets = keys.segment(0, RowBuffer.Part.OFFSETS);
      MemorySegment validity = keys.segment(0, RowBuffer.Part.VALIDITY);
      long bytesBefore = keys.segment(0, RowBuffer.Part.BYTES).byteSize();
      Object[][] more = new Object[200][];
      for (int i = 0; i < more.length; i++) {
        more[i] = new Object[] {longString(i)};
      }
      long[] moreHandles = fixture.findOrAppend(worker, more, 100);
      assertEquals(1, worker.chunkCount(0));
      assertTrue(keys.segment(0, RowBuffer.Part.BYTES).byteSize() > bytesBefore, "bytes grew");
      assertEquals(2, ownersOutstanding() - before, "replaced string bytes are released");
      assertEquals(offsets.address(), keys.segment(0, RowBuffer.Part.OFFSETS).address());
      assertEquals(validity.address(), keys.segment(0, RowBuffer.Part.VALIDITY).address());
      for (int i = 0; i < more.length; i++) {
        long local = moreHandles[i] & fixture.table.chunkMask;
        assertArrayEquals(
            longString(i).getBytes(StandardCharsets.UTF_8), keys.bytesAt(local, 0), "row " + i);
      }
      worker.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void chunkColumnsReadAsArrowAndStayAccountedUntilEveryViewIsReleased(SegmentLifetimeMode mode) {
    assumeFalse(ExecutionEnd.regionMode(mode), "region members cannot be published");
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
    try (HashTableFixture fixture = fixture(0, PhysicalTypeId.INT64);
        RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      Object[][] rows = new Object[300][];
      for (int i = 0; i < rows.length; i++) {
        rows[i] = new Object[] {i % 7 == 0 ? null : (long) i * 3};
      }
      fixture.publish(0, rows, 0);
      fixture.table.finalizeState();
      RowBuffer keys = fixture.table.chunkKeys(0, 0);
      int count = (int) fixture.table.chunkRows(0, 0);
      RowBuffer.Published validity = keys.retainForPublication(0, RowBuffer.Part.VALIDITY);
      RowBuffer.Published values = keys.retainForPublication(0, RowBuffer.Part.VALUES);
      assertTrue(values.offset() > 0, "the values are a slice after the entry region");
      AtomicInteger views = new AtomicInteger();
      ArrowBuf validityView =
          ArrowForeignViews.view(
              validity.retain(),
              allocator,
              validity.offset(),
              (count + 7) / 8,
              views::incrementAndGet);
      ArrowBuf valueView =
          ArrowForeignViews.view(
              values.retain(), allocator, values.offset(), count * 8L, views::incrementAndGet);
      long partitionBytes = fixture.table.partitionBytes(0);
      long outstanding = governor.outstandingBytes();
      fixture.table.releasePartition(0);
      long released = outstanding - partitionBytes;
      long held = governor.outstandingBytes();
      assertTrue(held > released, "the retained chunk stays accounted after partition release");
      for (int i = 0; i < count; i++) {
        boolean valid = (validityView.getByte(i >>> 3) >>> (i & 7) & 1) != 0;
        assertEquals(i % 7 != 0, valid, "validity of row " + i);
        if (valid) {
          assertEquals((long) i * 3, valueView.getLong(i * 8L), "value of row " + i);
        }
      }
      validityView.close();
      valueView.close();
      assertEquals(2, views.get());
      PublicationRetain first = validity.retain();
      first.close();
      assertEquals(held, governor.outstandingBytes(), "one retain still holds the chunk");
      values.retain().close();
      assertEquals(released, governor.outstandingBytes(), "the last retain returns the chunk");
    }
  }

  @Test
  void releasingAPartitionReturnsItsChunkAndStringBytes() {
    try (HashTableFixture fixture = fixture(1, PhysicalTypeId.STRING)) {
      Object[][] rows = new Object[600][];
      for (int i = 0; i < rows.length; i++) {
        rows[i] = new Object[] {longString(i)};
      }
      fixture.publish(0, rows, 0);
      fixture.table.finalizeState();
      int released = fixture.table.partitionOf(fixture.hashOf(longString(0)));
      int kept = 1 - released;
      long bytes = fixture.table.partitionBytes(released);
      assertTrue(bytes > 0);
      long outstanding = governor.outstandingBytes();
      fixture.table.releasePartition(released);
      assertEquals(outstanding - bytes, governor.outstandingBytes());
      assertEquals(0, fixture.table.partitionBytes(released));
      int checked = 0;
      for (int i = 0; i < rows.length; i++) {
        if (fixture.table.partitionOf(fixture.hashOf(longString(i))) == kept) {
          assertEquals(1, fixture.entries(longString(i)).size(), "kept row " + i);
          checked++;
        }
      }
      assertTrue(checked > 0, "the other partition holds rows");
    }
  }

  /** "Chunks fill their rounded allocation". */
  @Test
  void chunksFillTheirRoundedAllocationUpToTheRowBound() {
    for (PhysicalTypeId[] keys :
        new PhysicalTypeId[][] {
          {PhysicalTypeId.INT64},
          {PhysicalTypeId.INT64, PhysicalTypeId.INT64, PhysicalTypeId.INTERNAL_ID},
          {PhysicalTypeId.STRING}
        }) {
      try (HashTableFixture fixture = fixture(0, keys)) {
        HashTable table = fixture.table;
        int max = 1 << ExecutionOptions.DEFAULT_JOIN_CHUNK_SHIFT;
        int capacity = 0;
        for (int c = 0; c < 20; c++) {
          int next = table.nextChunkCapacity(capacity);
          long rounded = MemorySizes.roundedAllocationBytes(table.chunkGroupBytes(next));
          assertTrue(next <= max, "chunk " + c + ": " + next);
          if (next < max) {
            assertTrue(
                table.chunkGroupBytes(next + 1) > rounded,
                "chunk " + c + " of " + next + " rows leaves a row of its " + rounded + " bytes");
          }
          capacity = next;
        }
        // Steady state at the row bound: a power of two, filled, and stable.
        long steady = MemorySizes.roundedAllocationBytes(table.chunkGroupBytes(capacity));
        assertEquals(1, Long.bitCount(steady), "steady chunk bytes " + steady);
        assertTrue(table.chunkGroupBytes(capacity + 1) > steady);
        assertEquals(capacity, table.nextChunkCapacity(capacity));
        assertTrue(capacity >= max / 2, "steady capacity " + capacity);
      }
    }
  }

  /** The sizing that reuses its arrays equals the group layout a chunk allocates. */
  @Test
  void chunkGroupBytesEqualsTheAllocatedGroupLayout() {
    List<Supplier<HashTableFixture>> fixtures =
        List.of(
            () -> fixture(0, PhysicalTypeId.INT64),
            () -> fixture(0, PhysicalTypeId.BOOL, PhysicalTypeId.INT128, PhysicalTypeId.STRING),
            () -> fixture(0, PhysicalTypeId.INTERNAL_ID, PhysicalTypeId.INT16),
            () ->
                HashTableFixture.nested(
                    governor,
                    ExecutionOptions.withThreads(1).withHashPartitionBits(0),
                    NestedKeyTypes.ALL,
                    KeyEquality.GROUPING,
                    false));
    for (Supplier<HashTableFixture> opening : fixtures) {
      try (HashTableFixture fixture = opening.get()) {
        for (int rows : new int[] {1, 63, 64, 65, 256, 337, 4096, 10_811, 16_384}) {
          long[] offsets = fixture.table.chunkOffsets(rows);
          assertEquals(
              offsets[offsets.length - 1],
              fixture.table.chunkGroupBytes(rows),
              fixture.types + " at " + rows + " rows");
        }
      }
    }
  }

  /**
   * A join build starts its partitions with a small chunk, so a build of a few rows zeroes no
   * 256-row region per partition, and its later chunks still grow to the row bound with every entry
   * reachable through its reference.
   */
  @Test
  void aJoinTableStartsWithASmallChunkAndKeepsItsReferences() {
    try (HashTableFixture grouping = fixture(0, PhysicalTypeId.INT64)) {
      assertTrue(grouping.table.nextChunkCapacity(0) >= HashTable.FIRST_CHUNK_ROWS);
    }
    try (HashTableFixture join =
        new HashTableFixture(
            governor,
            ExecutionOptions.withThreads(1).withHashPartitionBits(0),
            List.of(PhysicalTypeId.INT64),
            KeyEquality.JOIN,
            0,
            HashTable.NO_ROW_LIMIT,
            false)) {
      int first = join.table.nextChunkCapacity(0);
      assertTrue(
          first >= HashTable.JOIN_FIRST_CHUNK_ROWS && first < HashTable.FIRST_CHUNK_ROWS,
          "join first chunk " + first);

      Object[][] rows = new Object[5_000][];
      for (int i = 0; i < rows.length; i++) {
        rows[i] = new Object[] {(long) i * 7};
      }
      join.publish(0, rows, 0);
      join.table.finalizeState();
      assertTrue(join.table.chunkCount(0) > 3, "chunks " + join.table.chunkCount(0));
      assertEquals(first, join.table.chunkKeys(0, 0).capacity());
      for (int i = 0; i < rows.length; i++) {
        assertEquals(List.of((long) i), join.lookup(rows[i]), "row " + i);
      }
    }
  }
}
