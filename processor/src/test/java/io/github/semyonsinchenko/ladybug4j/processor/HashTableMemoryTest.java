package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The hash table's memory contract (tasks 3.6-3.8): independent partition release, cleanup after a
 * failing worker, the memory-limit diagnostic, Arrow-layout partition buffers, a heap object count
 * independent of entries, and the steady-state append and lookup allocation budget.
 */
class HashTableMemoryTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());

  private static Object[][] longRows(int count, int modulo) {
    Object[][] rows = new Object[count][];
    for (int i = 0; i < count; i++) {
      rows[i] = new Object[] {(long) (i % modulo)};
    }
    return rows;
  }

  // ---------------------------------------------------------------------------------------------
  // Release and cleanup.

  @Test
  void releasingOnePartitionReturnsItsBytesAndLeavesTheOthersReadable() {
    try (HashTableFixture fixture =
        new HashTableFixture(governor, HashTableTest.options(4, 10, false), PhysicalTypeId.INT64)) {
      fixture.publish(0, longRows(6000, 2000), 0);
      fixture.publish(1, longRows(3000, 2000), 6000);
      fixture.table.finalizeState();
      int released = fixture.table.partitionOf(fixture.hashOf(5L));
      long partitionBytes = fixture.table.partitionBytes(released);
      long before = governor.outstandingBytes();
      assertTrue(partitionBytes > 0);
      fixture.table.releasePartition(released);
      assertEquals(before - partitionBytes, governor.outstandingBytes());
      assertEquals(0, fixture.table.partitionBytes(released));
      fixture.table.releasePartition(released);
      assertEquals(before - partitionBytes, governor.outstandingBytes(), "release runs once");
      int checked = 0;
      for (long key = 0; key < 2000; key++) {
        if (fixture.table.partitionOf(fixture.hashOf(key)) == released) {
          long probe = key;
          assertThrows(IllegalStateException.class, () -> fixture.lookup(probe));
          continue;
        }
        List<Long> expected = new ArrayList<>(List.of(key, key + 2000, key + 4000, key + 6000));
        if (key < 1000) {
          expected.add(key + 8000);
        }
        assertEquals(expected, fixture.lookup(key));
        checked++;
      }
      assertTrue(checked > 1500, "lookups in other partitions: " + checked);
    }
    MemoryMetrics.Snapshot metrics = governor.metrics().snapshot();
    assertEquals(metrics.ownersAllocated(), metrics.ownersReleased(), "each owner released once");
    assertEquals(metrics.leasesRetained(), metrics.leasesReleased(), "each lease released once");
  }

  @Test
  void aWorkerFailingWhileAppendingLeavesNoLeak() {
    MemoryGovernor small = new MemoryGovernor(64 * 1024, new MemoryMetrics());
    HashTableFixture fixture =
        new HashTableFixture(governor, HashTableTest.options(4, 14, false), PhysicalTypeId.STRING);
    Object[][] rows = new Object[5000][];
    for (int i = 0; i < rows.length; i++) {
      rows[i] = new Object[] {"key-" + i};
    }
    fixture.publish(0, rows, 0);
    fixture.publish(1, rows, 5000);
    HashTable.WorkerPartitions failing = fixture.table.openPartitions(small, 2, 0, 2048);
    assertThrows(MemoryLimitExceededException.class, () -> fixture.appendTo(failing, rows, 0));
    // The failing worker closes its unpublished partitions; the table closes the published ones.
    failing.close();
    fixture.table.close();
    JoinTestPlans.assertScopesReleased(fixture.scope);
    fixture.close();
    assertEquals(0, small.outstandingBytes());
    MemoryMetrics.Snapshot metrics = small.metrics().snapshot();
    assertEquals(metrics.ownersAllocated(), metrics.ownersReleased());
  }

  @Test
  void aGovernorLimitBelowTheBuildStateFailsWithTheMemoryLimitDiagnostic() {
    MemoryGovernor limited = new MemoryGovernor(256 * 1024, new MemoryMetrics());
    HashTableFixture fixture =
        new HashTableFixture(governor, HashTableTest.options(4, 14, false), PhysicalTypeId.INT64);
    HashTable.WorkerPartitions partitions = fixture.table.openPartitions(limited, 0, 0, 2048);
    MemoryLimitExceededException denial =
        assertThrows(
            MemoryLimitExceededException.class,
            () -> fixture.appendTo(partitions, longRows(100_000, 100_000), 0));
    assertEquals(
        QueryExecutionException.MEMORY_LIMIT,
        QueryExecutionException.failed(denial, 1, 0).diagnosticId());
    partitions.close();
    fixture.table.close();
    JoinTestPlans.assertScopesReleased(fixture.scope);
    fixture.close();
    assertEquals(0, limited.outstandingBytes());
    MemoryMetrics.Snapshot metrics = limited.metrics().snapshot();
    assertEquals(metrics.ownersAllocated(), metrics.ownersReleased());
    assertEquals(metrics.leasesRetained(), metrics.leasesReleased());
  }

  // ---------------------------------------------------------------------------------------------
  // Arrow layout.

  /**
   * Every key, payload, and hash buffer of a built partition wraps as an Arrow vector without a
   * copy, through the sanctioned publication retain, and reads back the appended values and nulls.
   */
  @Test
  void partitionColumnsReadAsArrowVectorsWithoutCopying() {
    List<PhysicalTypeId> types =
        List.of(
            PhysicalTypeId.INT64,
            PhysicalTypeId.STRING,
            PhysicalTypeId.BOOL,
            PhysicalTypeId.INTERNAL_ID);
    Object[][] rows = new Object[300][];
    for (int i = 0; i < rows.length; i++) {
      rows[i] =
          new Object[] {
            i % 11 == 0 ? null : (long) i * 3,
            i % 13 == 0 ? null : "v" + i,
            i % 7 == 0 ? null : i % 2 == 0,
            i % 17 == 0 ? null : new long[] {i % 3, i}
          };
    }
    try (HashTableFixture fixture =
            new HashTableFixture(
                governor,
                HashTableTest.options(0, 14, false),
                types,
                HashTable.NullKeys.EQUAL,
                0,
                HashTable.NO_ROW_LIMIT,
                false);
        BufferAllocator allocator = new RootAllocator()) {
      fixture.publish(0, rows, 0);
      long copied = governor.metrics().snapshot().totalCopiedBytes();
      fixture.table.finalizeState();
      HashTable table = fixture.table;
      assertEquals(2, table.chunkCount(0), "256 rows, then 44 in the second chunk");
      AtomicInteger releases = new AtomicInteger();
      int row = 0;
      for (int c = 0; c < table.chunkCount(0); c++) {
        int count = (int) table.chunkRows(0, c);
        RowBuffer keys = table.chunkKeys(0, c);
        RowBuffer payloads = table.chunkPayloads(0, c);
        List<PublicationRetain> retains = new ArrayList<>();
        List<FieldVector> vectors = new ArrayList<>();
        try {
          BigIntVector int64 = new BigIntVector("int64", allocator);
          load(int64, count, keys, 0, retains, allocator, releases, RowBuffer.Part.VALUES, 8);
          vectors.add(int64);
          LargeVarCharVector strings = new LargeVarCharVector("string", allocator);
          loadStrings(strings, count, keys, 1, retains, allocator, releases);
          vectors.add(strings);
          BitVector bools = new BitVector("bool", allocator);
          load(bools, count, keys, 2, retains, allocator, releases, RowBuffer.Part.VALUES, 0);
          vectors.add(bools);
          BigIntVector tableIds = new BigIntVector("tableId", allocator);
          load(tableIds, count, keys, 3, retains, allocator, releases, RowBuffer.Part.VALUES, 8);
          vectors.add(tableIds);
          BigIntVector offsets = new BigIntVector("offset", allocator);
          load(offsets, count, keys, 3, retains, allocator, releases, RowBuffer.Part.OFFSETS, 8);
          vectors.add(offsets);
          BigIntVector numbers = new BigIntVector("number", allocator);
          load(numbers, count, payloads, 0, retains, allocator, releases, RowBuffer.Part.VALUES, 8);
          vectors.add(numbers);
          PublicationRetain region = table.retainEntryRegion(0, c);
          retains.add(region);
          BigIntVector hashes = new BigIntVector("hash", allocator);
          ArrowBuf hashView =
              region.exportView(allocator, 0, count * 8L, releases::incrementAndGet);
          hashes.loadFieldBuffers(
              new ArrowFieldNode(count, 0), List.of(allocator.getEmpty(), hashView));
          hashView.close();
          vectors.add(hashes);
          for (int local = 0; local < count; local++, row++) {
            Object[] expected = rows[row];
            assertEquals(row, numbers.get(local), "entries keep append order");
            assertEquals(expected[0] == null, int64.isNull(local));
            if (expected[0] != null) {
              assertEquals((long) expected[0], int64.get(local));
            }
            assertEquals(expected[1] == null, strings.isNull(local));
            if (expected[1] != null) {
              assertEquals(
                  expected[1],
                  new String(strings.get(local), StandardCharsets.UTF_8),
                  "row " + row);
            }
            assertEquals(expected[2] == null, bools.isNull(local));
            if (expected[2] != null) {
              assertEquals((boolean) expected[2] ? 1 : 0, bools.get(local), "row " + row);
            }
            assertEquals(expected[3] == null, tableIds.isNull(local));
            if (expected[3] != null) {
              assertEquals(((long[]) expected[3])[0], tableIds.get(local));
              assertEquals(((long[]) expected[3])[1], offsets.get(local));
            }
            assertEquals(fixture.hashOf(expected), hashes.get(local), "row " + row);
          }
        } finally {
          for (FieldVector vector : vectors) {
            vector.close();
          }
          for (PublicationRetain retain : retains) {
            retain.close();
          }
        }
      }
      assertEquals(300, row);
      assertTrue(releases.get() > 0, "every view released through Arrow");
      assertEquals(copied, governor.metrics().snapshot().totalCopiedBytes(), "nothing copied");
    }
  }

  /** Loads validity and one value buffer of {@code column} into a fixed-width vector. */
  private static void load(
      FieldVector vector,
      int count,
      RowBuffer buffer,
      int column,
      List<PublicationRetain> retains,
      BufferAllocator allocator,
      AtomicInteger releases,
      RowBuffer.Part part,
      int width) {
    RowBuffer.Published validity = buffer.retainForPublication(column, RowBuffer.Part.VALIDITY);
    retains.add(validity.retain());
    RowBuffer.Published values = buffer.retainForPublication(column, part);
    retains.add(values.retain());
    int nulls = 0;
    for (int row = 0; row < count; row++) {
      nulls += buffer.isNull(row, column) ? 1 : 0;
    }
    long valueBytes = width == 0 ? (count + 7) / 8 : (long) count * width;
    ArrowBuf validityView =
        validity
            .retain()
            .exportView(allocator, validity.offset(), (count + 7) / 8, releases::incrementAndGet);
    ArrowBuf valueView =
        values
            .retain()
            .exportView(allocator, values.offset(), valueBytes, releases::incrementAndGet);
    vector.loadFieldBuffers(new ArrowFieldNode(count, nulls), List.of(validityView, valueView));
    validityView.close();
    valueView.close();
  }

  private static void loadStrings(
      LargeVarCharVector vector,
      int count,
      RowBuffer buffer,
      int column,
      List<PublicationRetain> retains,
      BufferAllocator allocator,
      AtomicInteger releases) {
    RowBuffer.Published validity = buffer.retainForPublication(column, RowBuffer.Part.VALIDITY);
    retains.add(validity.retain());
    RowBuffer.Published offsets = buffer.retainForPublication(column, RowBuffer.Part.OFFSETS);
    retains.add(offsets.retain());
    RowBuffer.Published bytes = buffer.retainForPublication(column, RowBuffer.Part.BYTES);
    retains.add(bytes.retain());
    int nulls = 0;
    for (int row = 0; row < count; row++) {
      nulls += buffer.isNull(row, column) ? 1 : 0;
    }
    ArrowBuf validityView =
        validity
            .retain()
            .exportView(allocator, validity.offset(), (count + 7) / 8, releases::incrementAndGet);
    ArrowBuf offsetView =
        offsets
            .retain()
            .exportView(allocator, offsets.offset(), (count + 1) * 8L, releases::incrementAndGet);
    ArrowBuf byteView =
        bytes
            .retain()
            .exportView(
                allocator, bytes.offset(), buffer.stringBytes(column), releases::incrementAndGet);
    vector.loadFieldBuffers(
        new ArrowFieldNode(count, nulls), List.of(validityView, offsetView, byteView));
    validityView.close();
    offsetView.close();
    byteView.close();
  }

  // ---------------------------------------------------------------------------------------------
  // Heap objects and steady-state allocation.

  @Test
  void liveHeapObjectsDifferOnlyByTheChunkCount() {
    // One partition of 2^14-row chunks: 1 000 rows in 3 chunks (256 + 512 + 1024), 2 000 in 4,
    // and 100 000 in 12 (6 doubling chunks up to 8192, then 16384 each).
    long[] three = tableObjects(1_000);
    long[] four = tableObjects(2_000);
    long[] twelve = tableObjects(100_000);
    assertEquals(3, three[1]);
    assertEquals(4, four[1]);
    assertEquals(12, twelve[1]);
    long perChunk = four[0] - three[0];
    assertTrue(perChunk > 0 && perChunk <= 32, "objects per chunk: " + perChunk);
    assertEquals(9 * perChunk, twelve[0] - three[0], "linear in chunks, not in entries");
  }

  /** The objects reachable from a finalized one-partition table of {@code rows} entries. */
  private long[] tableObjects(int rows) {
    try (HashTableFixture fixture =
        new HashTableFixture(governor, HashTableTest.options(0, 14, false), PhysicalTypeId.INT64)) {
      fixture.publish(0, longRows(rows, rows), 0);
      fixture.table.finalizeState();
      return new long[] {reachableObjects(fixture.table), fixture.table.chunkCount(0)};
    }
  }

  /**
   * Counts the objects reachable from {@code root} through processor-package objects, arrays, and
   * lists; foreign objects (segments, owners, leases, governor, context) are counted once, not
   * traversed.
   */
  static long reachableObjects(Object root) {
    Map<Object, Boolean> seen = new IdentityHashMap<>();
    List<Object> stack = new ArrayList<>();
    stack.add(root);
    while (!stack.isEmpty()) {
      Object object = stack.removeLast();
      if (object == null || seen.put(object, true) != null) {
        continue;
      }
      Class<?> type = object.getClass();
      if (object instanceof ExecutionContext) {
        continue;
      }
      if (object instanceof List<?> list) {
        stack.addAll(list);
        continue;
      }
      if (object instanceof java.util.concurrent.atomic.AtomicReferenceArray<?> array) {
        for (int i = 0; i < array.length(); i++) {
          stack.add(array.get(i));
        }
        continue;
      }
      if (type.isArray()) {
        if (!type.getComponentType().isPrimitive()) {
          for (Object element : (Object[]) object) {
            stack.add(element);
          }
        }
        continue;
      }
      if (!type.getPackageName().equals(HashTable.class.getPackageName())) {
        continue;
      }
      for (Class<?> current = type;
          current != null && current.getPackageName().equals(type.getPackageName());
          current = current.getSuperclass()) {
        for (Field field : current.getDeclaredFields()) {
          if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
            continue;
          }
          field.setAccessible(true);
          try {
            stack.add(field.get(object));
          } catch (IllegalAccessException e) {
            throw new AssertionError(e);
          }
        }
      }
    }
    return seen.size();
  }

  @Test
  @Timeout(300)
  void steadyStateAppendAndLookupStayWithinTheShellBudget() {
    for (PhysicalTypeId type :
        new PhysicalTypeId[] {
          PhysicalTypeId.INT64, PhysicalTypeId.STRING, PhysicalTypeId.INTERNAL_ID
        }) {
      checkAppendBudget(type);
      checkLookupBudget(type);
    }
  }

  private static Object keyOf(PhysicalTypeId type, long value) {
    return switch (type) {
      case INT64 -> value;
      // At most eight bytes: string bytes start at eight per chunk row and never grow.
      case STRING -> "k" + value;
      case INTERNAL_ID -> new long[] {value % 3, value};
      default -> throw new AssertionError(type);
    };
  }

  private void checkAppendBudget(PhysicalTypeId type) {
    try (HashTableFixture fixture =
        new HashTableFixture(governor, HashTableTest.options(4, 14, false), type)) {
      Object[][] rows = new Object[256][];
      for (int i = 0; i < rows.length; i++) {
        rows[i] = new Object[] {keyOf(type, i * 7919L)};
      }
      HashTable.WorkerPartitions partitions = fixture.table.openPartitions(governor, 0, 0, 256);
      VectorView[] keys = fixture.load(rows, 0, rows.length);
      VectorView hashes = fixture.hashes.view();
      VectorView[] payloads = {fixture.ids.view()};
      int[] tuples = new int[rows.length];
      for (int i = 0; i < tuples.length; i++) {
        tuples[i] = i;
      }
      int[] keyFlat = {-1};
      int[] payloadFlat = {-1};
      VectorView[][] noLists = new VectorView[0][];
      int[][] noListRows = new int[0][];
      int[] noCounts = new int[0];
      Runnable batch =
          () ->
              partitions.append(
                  keys,
                  keyFlat,
                  hashes,
                  payloads,
                  payloadFlat,
                  tuples,
                  tuples.length,
                  noLists,
                  noListRows,
                  noCounts,
                  1);
      // The governor allocates only when a partition opens a new chunk.
      for (int i = 0; i < 300; i++) {
        long chunks = chunks(partitions);
        long owners = governor.metrics().snapshot().ownersAllocated();
        batch.run();
        long newChunks = chunks(partitions) - chunks;
        long newOwners = governor.metrics().snapshot().ownersAllocated() - owners;
        assertEquals(newChunks == 0, newOwners == 0, type + " batch " + i + " owners " + newOwners);
      }
      long bytes = AllocationBudget.bytesPerIteration(200, 100, batch);
      assertTrue(
          bytes <= OperatorLocalState.BATCH_SHELL_BUDGET_BYTES,
          type + " append allocated " + bytes + " heap bytes per 256-row batch");
      partitions.close();
    }
  }

  private static long chunks(HashTable.WorkerPartitions partitions) {
    long total = 0;
    for (int p = 0; p < 16; p++) {
      total += partitions.chunkCount(p);
    }
    return total;
  }

  private void checkLookupBudget(PhysicalTypeId type) {
    try (HashTableFixture fixture =
        new HashTableFixture(governor, HashTableTest.options(4, 14, false), type)) {
      Object[][] rows = new Object[20_000][];
      for (int i = 0; i < rows.length; i++) {
        rows[i] = new Object[] {keyOf(type, i)};
      }
      fixture.publish(0, rows, 0);
      fixture.table.finalizeState();
      Object[][] probes = new Object[256][];
      for (int i = 0; i < probes.length; i++) {
        probes[i] = new Object[] {keyOf(type, i * 101L)};
      }
      VectorView probe = fixture.load(probes, 0, probes.length)[0];
      VectorView hashes = fixture.hashes.view();
      HashTable table = fixture.table;
      long[] found = new long[1];
      Runnable batch =
          () -> {
            for (int position = 0; position < 256; position++) {
              long hash = hashes.getLong(position);
              for (long entry = table.first(hash);
                  entry != HashTable.NO_ENTRY;
                  entry = table.next(entry)) {
                if (table.hash(entry) == hash
                    && table.keyEquals(
                        0, entry, table.keyShape(0), probe, position, fixture.nested)) {
                  found[0]++;
                }
              }
            }
          };
      long owners = governor.metrics().snapshot().ownersAllocated();
      long bytes = AllocationBudget.bytesPerIteration(200, 100, batch);
      assertEquals(owners, governor.metrics().snapshot().ownersAllocated(), "no native lookup");
      assertTrue(bytes <= 64, type + " lookup allocated " + bytes + " heap bytes per batch");
      assertTrue(found[0] > 0);
      found[0] = 0;
      batch.run();
      assertEquals(199, found[0], type + ": keys below 20 000 of 256 probes stepping by 101");
    }
  }
}
