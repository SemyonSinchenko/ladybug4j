package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.ArrowForeignViews;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.scan.TableColumnGather;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The hash table's memory contract: independent partition release, cleanup after a failing worker,
 * the memory-limit diagnostic, Arrow-layout partition buffers, a heap object count independent of
 * entries, and the steady-state append and lookup allocation budget.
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
                KeyEquality.GROUPING,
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
              ArrowForeignViews.view(region, allocator, 0, count * 8L, releases::incrementAndGet);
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
        ArrowForeignViews.view(
            validity.retain(),
            allocator,
            validity.offset(),
            (count + 7) / 8,
            releases::incrementAndGet);
    ArrowBuf valueView =
        ArrowForeignViews.view(
            values.retain(), allocator, values.offset(), valueBytes, releases::incrementAndGet);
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
        ArrowForeignViews.view(
            validity.retain(),
            allocator,
            validity.offset(),
            (count + 7) / 8,
            releases::incrementAndGet);
    ArrowBuf offsetView =
        ArrowForeignViews.view(
            offsets.retain(),
            allocator,
            offsets.offset(),
            (count + 1) * 8L,
            releases::incrementAndGet);
    ArrowBuf byteView =
        ArrowForeignViews.view(
            bytes.retain(),
            allocator,
            bytes.offset(),
            buffer.stringBytes(column),
            releases::incrementAndGet);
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
    // One partition of at most 2^14-row chunks, growing geometrically.
    int threeChunks;
    int fourChunks;
    int manyChunks;
    try (HashTableFixture probe = memoryFixture()) {
      threeChunks = probe.rowsOpeningChunk(3);
      fourChunks = probe.rowsOpeningChunk(4);
      manyChunks = probe.chunksHolding(100_000);
    }
    long[] three = tableObjects(threeChunks);
    long[] four = tableObjects(fourChunks);
    long[] many = tableObjects(100_000);
    assertEquals(3, three[1]);
    assertEquals(4, four[1]);
    assertEquals(manyChunks, many[1]);
    assertTrue(manyChunks >= 10, "chunks of 100 000 entries: " + manyChunks);
    long perChunk = four[0] - three[0];
    assertTrue(perChunk > 0 && perChunk <= 32, "objects per chunk: " + perChunk);
    assertEquals(
        (manyChunks - 3) * perChunk, many[0] - three[0], "linear in chunks, not in entries");
  }

  private HashTableFixture memoryFixture() {
    return new HashTableFixture(
        governor, HashTableTest.options(0, 14, false), PhysicalTypeId.INT64);
  }

  /** The objects reachable from a finalized one-partition table of {@code rows} entries. */
  private long[] tableObjects(int rows) {
    try (HashTableFixture fixture = memoryFixture()) {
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

  @Tag("allocation")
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

  /**
   * Node values stored as the payloads of their internal-ID keys, through the aggregate's
   * find-or-append path with new keys every batch, allocate no more than the batch shell budget per
   * batch, and governed memory only for new chunks, the geometric growth of each chunk's payload
   * string region, and directory growth.
   */
  @Tag("allocation")
  @Test
  @Timeout(300)
  void nodeValuePayloadsStayWithinTheShellBudget() {
    LogicalType node =
        LogicalType.node(
            List.of(
                new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID),
                new LogicalType.StructField("_LABEL", LogicalType.STRING),
                new LogicalType.StructField("id", LogicalType.INT64),
                new LogicalType.StructField("score", LogicalType.of(LogicalTypeId.INT32)),
                new LogicalType.StructField("w", LogicalType.of(LogicalTypeId.DOUBLE))));
    try (HashTableFixture fixture =
        HashTableFixture.withPayload(
            governor,
            HashTableTest.options(4, 14, false),
            List.of(LogicalType.INTERNAL_ID),
            NestedVectors.layoutOf(node))) {
      int rows = 256;
      List<Object> values = new ArrayList<>(rows);
      for (int i = 0; i < rows; i++) {
        values.add(
            NestedTestValues.struct(
                new InternalId(0, i), "P", (long) i, i % 5 == 1 ? null : i, i + 0.5));
      }
      HashTable.WorkerPartitions partitions = fixture.table.openPartitions(governor, 0, 0, rows);
      // Large enough that the measured batches never reset the directory and seal partitions.
      partitions.openDirectory(1 << 20);
      int[] tuples = new int[rows];
      for (int i = 0; i < tuples.length; i++) {
        tuples[i] = i;
      }
      int[] keyFlat = {-1};
      int[] payloadFlat = {-1};
      long[] handles = new long[rows];
      long[] next = {0};
      Object[][] keyRows = new Object[rows][];
      for (int i = 0; i < rows; i++) {
        keyRows[i] = new Object[] {new long[] {0, i}};
      }
      VectorView[] keys = fixture.load(keyRows, 0, rows);
      // After the load, whose chunk reset clears every vector of the chunk, payloads included.
      NestedTestValues.write(fixture.ids, values);
      VectorView[] payloads = {fixture.ids.view()};
      VectorView hashes = fixture.hashes.view();
      Runnable batch =
          () -> {
            // New internal-ID keys every batch: rewrite the key offsets and hashes in place.
            long base = next[0];
            for (int i = 0; i < rows; i++) {
              keys[0].setId(i, 0, base + i);
              hashes.setLong(i, 0x9E3779B97F4A7C15L * (base + i + 1));
            }
            next[0] += rows;
            partitions.findOrAppend(
                keys, keyFlat, hashes, payloads, payloadFlat, tuples, rows, handles);
          };
      long firstOwners = governor.metrics().snapshot().ownersAllocated();
      for (int i = 0; i < 300; i++) {
        batch.run();
      }
      long resets = partitions.resets();
      long bytes = AllocationBudget.bytesPerIteration(200, 100, batch);
      long owners = governor.metrics().snapshot().ownersAllocated() - firstOwners;
      long newResets = partitions.resets() - resets;
      // Per chunk: its region, plus the 1-byte-per-row label region, which starts at >= 2 bytes and
      // at least doubles per growth, so it takes <= 1 + ceil(log2(rows)) owners; the directory
      // doubles from 2^10 to at most 2^20 slots. Allocating per batch would cost ~1 owner per
      // batch and partition, ~1,000 per full chunk.
      long bound = 20 - 10; // directory doublings from 2^10 to 2^20 slots
      long chunks = 0;
      for (int p = 0; p < 16; p++) {
        for (int c = 0; c < partitions.chunkCount(p); c++) {
          int chunkRows = partitions.chunkRows(p, c);
          bound += 2 + (64 - Long.numberOfLeadingZeros(Math.max(1, chunkRows - 1)));
          chunks++;
        }
      }
      String measured = owners + " owners, bound " + bound + ", " + chunks + " chunks";
      assertEquals(0, newResets, measured + ", " + newResets + " resets");
      assertTrue(owners <= bound, measured);
      assertTrue(
          bytes <= OperatorLocalState.BATCH_SHELL_BUDGET_BYTES,
          "node payload append allocated " + bytes + " heap bytes per 256-row batch");
      partitions.closeDirectory();
      partitions.close();
    }
  }

  /**
   * Hash-aggregate requirement "Graph value payloads": node values with INT32, DOUBLE, STRING and
   * LIST(STRING) leaves and nulls, stored as the payloads of new internal-ID keys every batch
   * through the aggregate's find-or-append path, stay within the batch shell heap budget without a
   * directory reset, and the stored payloads read back through the scan's payload gather as the
   * input values. Governed owners are not bounded here: the payload store's string and list regions
   * grow geometrically within a chunk.
   */
  @Tag("allocation")
  @Test
  @Timeout(300)
  void nodeValuePayloadsWithListsStayWithinTheShellBudget() {
    List<LogicalType.StructField> properties =
        List.of(
            new LogicalType.StructField("id", LogicalType.INT64),
            new LogicalType.StructField("score", LogicalType.of(LogicalTypeId.INT32)),
            new LogicalType.StructField("w", LogicalType.of(LogicalTypeId.DOUBLE)),
            new LogicalType.StructField("tags", LogicalType.list(LogicalType.STRING)));
    List<Object> values = new ArrayList<>();
    for (int i = 0; i < PAYLOAD_ROWS; i++) {
      values.add(
          NestedTestValues.struct(
              new InternalId(0, i),
              "P",
              (long) i,
              i % 5 == 1 ? null : i,
              i % 7 == 2 ? null : i + 0.5,
              i % 3 == 0
                  ? null
                  : i % 3 == 1 ? NestedTestValues.list() : NestedTestValues.list("t" + i, null)));
    }
    checkStoredNodePayloads(properties, values);
  }

  private static final int PAYLOAD_ROWS = 256;

  /**
   * Stores node values of {@code properties} (after {@code _ID} and {@code _LABEL}) as the payloads
   * of new internal-ID keys every batch and checks: no directory reset, the batch shell heap
   * budget, and that the first and last batches' stored payloads read back as {@code values}, with
   * DOUBLE leaves as raw bits.
   */
  private void checkStoredNodePayloads(
      List<LogicalType.StructField> properties, List<Object> values) {
    List<LogicalType.StructField> fields = new ArrayList<>();
    fields.add(new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID));
    fields.add(new LogicalType.StructField("_LABEL", LogicalType.STRING));
    fields.addAll(properties);
    LogicalType node = LogicalType.node(fields);
    VectorLayout layout = NestedVectors.layoutOf(node);
    try (HashTableFixture fixture =
        HashTableFixture.withPayload(
            governor,
            HashTableTest.options(4, 14, false),
            List.of(LogicalType.INTERNAL_ID),
            layout)) {
      int rows = PAYLOAD_ROWS;
      HashTable.WorkerPartitions partitions = fixture.table.openPartitions(governor, 0, 0, rows);
      // Large enough that the measured batches never reset the directory and seal partitions.
      partitions.openDirectory(1 << 20);
      int[] tuples = new int[rows];
      for (int i = 0; i < tuples.length; i++) {
        tuples[i] = i;
      }
      int[] keyFlat = {-1};
      int[] payloadFlat = {-1};
      long[] handles = new long[rows];
      long[] next = {0};
      Object[][] keyRows = new Object[rows][];
      for (int i = 0; i < rows; i++) {
        keyRows[i] = new Object[] {new long[] {0, i}};
      }
      VectorView[] keys = fixture.load(keyRows, 0, rows);
      // After the load, whose chunk reset clears every vector of the chunk, payloads included.
      NestedTestValues.write(fixture.ids, values);
      VectorView[] payloads = {fixture.ids.view()};
      VectorView hashes = fixture.hashes.view();
      Runnable batch =
          () -> {
            // New internal-ID keys every batch: rewrite the key offsets and hashes in place.
            long base = next[0];
            for (int i = 0; i < rows; i++) {
              keys[0].setId(i, 0, base + i);
              hashes.setLong(i, 0x9E3779B97F4A7C15L * (base + i + 1));
            }
            next[0] += rows;
            partitions.findOrAppend(
                keys, keyFlat, hashes, payloads, payloadFlat, tuples, rows, handles);
          };
      batch.run();
      long[] firstHandles = handles.clone();
      for (int i = 1; i < 300; i++) {
        batch.run();
      }
      long resets = partitions.resets();
      long bytes = AllocationBudget.bytesPerIteration(200, 100, batch);
      assertEquals(0, partitions.resets() - resets, "directory resets");
      assertTrue(
          bytes <= OperatorLocalState.BATCH_SHELL_BUDGET_BYTES,
          "node payload append allocated " + bytes + " heap bytes per 256-row batch");
      // The first and last batches' entries, read from the published table as the aggregate scan
      // reads them, hold the values stored at their first insert.
      partitions.closeDirectory();
      fixture.table.publish(0, partitions);
      fixture.table.finalizeRuns();
      try (TableColumnGather.Nested nested = TableColumnGather.nested(layout, governor);
          ValueVector out =
              ValueVector.allocate(
                  layout, TestPlans.capacity(), fixture.chunk.state(), governor, fixture.scope)) {
        for (long[] entries : new long[][] {firstHandles, handles}) {
          TableColumnGather.write(
              fixture.table,
              TableColumnGather.Part.PAYLOAD,
              ValueForm.of(layout),
              0,
              entries,
              tuples,
              rows,
              out,
              rows,
              nested,
              governor.metrics());
          for (int i = 0; i < rows; i++) {
            List<Object> expected = new ArrayList<>();
            for (Object field : ((NestedTestValues.Struct) values.get(i)).fields()) {
              expected.add(field instanceof Double d ? Double.doubleToRawLongBits(d) : field);
            }
            assertEquals(
                new NestedTestValues.Struct(expected),
                NestedTestValues.read(out.view(), i),
                "stored payload " + i);
          }
        }
      }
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
