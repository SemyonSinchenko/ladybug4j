package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Insert-or-find with the bounded worker directory, resets that seal runs, and run publication. */
class HashTableFindOrAppendTest {

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  private static ExecutionOptions options(int partitionBits) {
    return ExecutionOptions.withThreads(4).withHashPartitionBits(partitionBits);
  }

  private HashTableFixture fixture(ExecutionOptions options, PhysicalTypeId... types) {
    return new HashTableFixture(
        governor, options, List.of(types), KeyEquality.GROUPING, 8, HashTable.NO_ROW_LIMIT, false);
  }

  /** A comparable rendering of a key row, so equal keys map to equal strings. */
  private static String keyOf(Object[] row) {
    List<String> parts = new ArrayList<>();
    for (Object value : row) {
      parts.add(value instanceof long[] id ? Arrays.toString(id) : String.valueOf(value));
    }
    return parts.toString();
  }

  /** Asserts that rows share a handle exactly when their keys are equal; returns the key count. */
  private static int assertHandlesFollowKeys(Object[][] rows, long[] handles) {
    Map<String, Long> byKey = new HashMap<>();
    Map<Long, String> byHandle = new HashMap<>();
    for (int i = 0; i < rows.length; i++) {
      String key = keyOf(rows[i]);
      Long previous = byKey.putIfAbsent(key, handles[i]);
      if (previous != null) {
        assertEquals(previous, handles[i], "row " + i + " key " + key);
      }
      String other = byHandle.putIfAbsent(handles[i], key);
      if (other != null) {
        assertEquals(other, key, "handle " + handles[i] + " shared by different keys");
      }
    }
    return byKey.size();
  }

  private static Object[][] rows(int count, java.util.function.IntFunction<Object[]> row) {
    Object[][] rows = new Object[count][];
    for (int i = 0; i < count; i++) {
      rows[i] = row.apply(i);
    }
    return rows;
  }

  @Test
  void eachSupportedKeyTypeFindsOneEntryPerKeyWithNullEqualToNull() {
    Map<PhysicalTypeId, java.util.function.IntFunction<Object>> values =
        Map.of(
            PhysicalTypeId.BOOL, i -> i % 3 == 0 ? null : i % 3 == 1,
            PhysicalTypeId.INT64, i -> i % 11 == 0 ? null : (long) (i % 37) - 18,
            PhysicalTypeId.INT32, i -> i % 13 == 0 ? null : (long) (i % 29),
            PhysicalTypeId.STRING,
                i -> i % 17 == 0 ? null : "k" + (i % 23) + (i % 2 == 0 ? "-a-long-suffix" : ""),
            PhysicalTypeId.INTERNAL_ID, i -> i % 19 == 0 ? null : new long[] {i % 2, i % 31});
    for (Map.Entry<PhysicalTypeId, java.util.function.IntFunction<Object>> type :
        values.entrySet()) {
      try (HashTableFixture fixture = fixture(options(4), type.getKey())) {
        HashTable.WorkerPartitions worker =
            fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
        worker.openDirectory(1024);
        Object[][] rows = rows(5000, i -> new Object[] {type.getValue().apply(i)});
        long[] handles = fixture.findOrAppend(worker, rows, 0);
        int keys = assertHandlesFollowKeys(rows, handles);
        assertEquals(keys, worker.appendedEntries(), type.getKey().name());
        assertEquals(0, worker.resets(), type.getKey().name());
        // The entry of the first row with a key holds that row's number.
        for (int i = 0; i < rows.length; i++) {
          long handle = handles[i];
          long first =
              worker
                  .payloads(
                      (int) (handle >>> 48),
                      (int) ((handle & HashTable.REFERENCE_MASK) >>> fixture.table.chunkShift))
                  .getFixed(handle & fixture.table.chunkMask, 0);
          assertEquals(keyOf(rows[(int) first]), keyOf(rows[i]), type.getKey() + " row " + i);
        }
        worker.close();
      }
    }
  }

  @Test
  void aMultiColumnMixedKeyComparesEveryColumn() {
    try (HashTableFixture fixture =
        fixture(
            options(4), PhysicalTypeId.INTERNAL_ID, PhysicalTypeId.STRING, PhysicalTypeId.INT64)) {
      HashTable.WorkerPartitions worker =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      worker.openDirectory(4096);
      Object[][] rows =
          rows(
              6000,
              i ->
                  new Object[] {
                    new long[] {i % 2, i % 5},
                    i % 7 == 0 ? null : "s" + (i % 3),
                    i % 11 == 0 ? null : (long) (i % 4)
                  });
      long[] handles = fixture.findOrAppend(worker, rows, 0);
      assertEquals(assertHandlesFollowKeys(rows, handles), worker.appendedEntries());
      worker.close();
    }
  }

  /**
   * Integer-like keys of at most two words are compared through the directory's key words in calls
   * whose key views hold no null. Calls with and without nulls alternate, so null-free calls meet
   * entries (null keys included) that calls with nulls inserted, through directory growth and, with
   * a constant hash, through long probe runs; a key of three words keeps the stored compare.
   */
  @Test
  void keyWordsAgreeWithTheStoredCompareAcrossCallsWithAndWithoutNulls() {
    int batch = TestPlans.capacity();
    List<PhysicalTypeId[]> keySets =
        List.of(
            new PhysicalTypeId[] {PhysicalTypeId.INT8},
            new PhysicalTypeId[] {PhysicalTypeId.BOOL},
            new PhysicalTypeId[] {PhysicalTypeId.UINT64},
            new PhysicalTypeId[] {PhysicalTypeId.INT128},
            new PhysicalTypeId[] {PhysicalTypeId.INTERNAL_ID},
            new PhysicalTypeId[] {PhysicalTypeId.INT32, PhysicalTypeId.INT16},
            new PhysicalTypeId[] {PhysicalTypeId.INT64, PhysicalTypeId.INTERNAL_ID});
    for (PhysicalTypeId[] types : keySets) {
      for (boolean constantHash : new boolean[] {false, true}) {
        try (HashTableFixture fixture = fixture(options(2), types)) {
          if (constantHash) {
            fixture.forcedHash = 0x3C3C_0000_0000_0005L;
          }
          HashTable.WorkerPartitions worker =
              fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
          worker.openDirectory(16, 1 << 12);
          int distinct = constantHash ? 60 : 700;
          // Odd batches carry nulls, even batches none.
          Object[][] rows =
              rows(
                  6 * batch,
                  i -> {
                    boolean nulls = (i / batch) % 2 == 1;
                    Object[] row = new Object[types.length];
                    for (int k = 0; k < types.length; k++) {
                      row[k] =
                          nulls && (i + k) % 5 == 0
                              ? null
                              : keyValue(types[k], (int) ((i * 31L + k * 7L) % distinct));
                    }
                    return row;
                  });
          long[] handles = fixture.findOrAppend(worker, rows, 0);
          String where = Arrays.toString(types) + (constantHash ? " constant hash" : "");
          assertEquals(assertHandlesFollowKeys(rows, handles), worker.appendedEntries(), where);
          assertEquals(0, worker.resets(), where);
          worker.close();
        }
      }
    }
  }

  /**
   * A null key's value bytes are whatever its vector held before. An entry inserted for a null key
   * ahead of a key with those bytes in one probe run must not match that key in a call without
   * nulls: here the run starts at a reset, then a null whose row still holds 5 (or 0), then 5 and 0
   * without nulls, all under one hash.
   */
  @Test
  void anEntryWithANullKeyNeverMatchesThroughItsKeyWords() {
    try (HashTableFixture fixture = fixture(options(0), PhysicalTypeId.INT64)) {
      fixture.forcedHash = 0x7E7E_0000_0000_0001L;
      HashTable.WorkerPartitions worker =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      worker.openDirectory(16, 16);
      // Eight entries fill the run; 18 resets it and opens the next one.
      Object[][] first = rows(9, i -> new Object[] {i == 0 ? 5L : 10L + i});
      Object[][] withNull = {{null}};
      Object[][] after = {{5L}, {0L}};
      long[] a = fixture.findOrAppend(worker, first, 0);
      long[] b = fixture.findOrAppend(worker, withNull, 100);
      long[] c = fixture.findOrAppend(worker, after, 200);
      assertEquals(1, worker.resets());
      Object[][] lastRun = {first[8], withNull[0], after[0], after[1]};
      long[] handles = {a[8], b[0], c[0], c[1]};
      assertEquals(4, assertHandlesFollowKeys(lastRun, handles));
      worker.close();
    }
    // The mark survives growth: a fresh vector holds zeros under the null.
    try (HashTableFixture fixture = fixture(options(0), PhysicalTypeId.INT64)) {
      fixture.forcedHash = 0x7E7E_0000_0000_0001L;
      HashTable.WorkerPartitions worker =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      worker.openDirectory(2, 16);
      Object[][] withNull = {{null}, {31L}};
      Object[][] after = {{0L}};
      long[] a = fixture.findOrAppend(worker, withNull, 0);
      long[] b = fixture.findOrAppend(worker, after, 100);
      assertEquals(0, worker.resets());
      assertEquals(
          3,
          assertHandlesFollowKeys(
              new Object[][] {withNull[0], withNull[1], after[0]}, new long[] {a[0], a[1], b[0]}));
      worker.close();
    }
  }

  /** A value of key type {@code type} that differs for each {@code n} the type can tell apart. */
  private static Object keyValue(PhysicalTypeId type, int n) {
    return switch (type) {
      case BOOL -> n % 2 == 0;
      case INT8 -> (long) (byte) (n - 64);
      case INT16, INT32 -> (long) n - 300;
      case INT64, UINT64 -> n * 0x1_0000_0001L;
      case INT128 -> new long[] {n % 13, n / 13 - 20};
      case INTERNAL_ID -> new long[] {n % 3, n / 3};
      default -> throw new AssertionError(type);
    };
  }

  @Test
  void aConstantHashStillSeparatesKeys() {
    try (HashTableFixture fixture = fixture(options(4), PhysicalTypeId.INT64)) {
      fixture.forcedHash = 0x5A5A_0000_0000_0003L;
      HashTable.WorkerPartitions worker =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      worker.openDirectory(256);
      Object[][] rows = rows(3000, i -> new Object[] {(long) (i % 100)});
      long[] handles = fixture.findOrAppend(worker, rows, 0);
      assertEquals(100, assertHandlesFollowKeys(rows, handles));
      assertEquals(100, worker.appendedEntries());
      for (long handle : handles) {
        assertEquals(fixture.table.partitionOf(fixture.forcedHash), handle >>> 48);
      }
      worker.close();
    }
  }

  @Test
  void resetsKeepStoredEntriesAndAppendIntoTheSameChunk() {
    try (HashTableFixture fixture = fixture(options(0), PhysicalTypeId.INT64)) {
      HashTable.WorkerPartitions worker =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      worker.openDirectory(16);
      // 100 distinct keys, each twice in a row: a reset every 8 new entries.
      Object[][] first = rows(200, i -> new Object[] {(long) (i / 2)});
      long[] handles = fixture.findOrAppend(worker, first, 0);
      assertEquals(12, worker.resets());
      assertEquals(100, worker.appendedEntries());
      for (int i = 0; i < first.length; i += 2) {
        assertEquals(handles[i], handles[i + 1], "a key repeated before the next reset");
      }
      // The same keys again: after the next resets they open new entries after the stored ones.
      long[] again = fixture.findOrAppend(worker, first, 1000);
      assertEquals(200, worker.appendedEntries());
      for (int i = 0; i < first.length; i++) {
        long handle = handles[i];
        assertEquals(
            (long) (i / 2),
            worker.keys(handle).getFixed(handle & fixture.table.chunkMask, 0),
            "stored entry " + handle);
      }
      assertNotEquals(handles[0], again[0]);
      // A reset opens no chunk: 200 entries fit the first chunk.
      assertTrue(worker.chunkCapacity(0, 0) >= 256);
      assertEquals(1, worker.chunkCount(0));
      assertEquals(200, worker.chunkRows(0, 0));
      worker.close();
    }
  }

  @Test
  void theDirectoryStaysAtItsCapacityForTenTimesMoreGroups() {
    try (HashTableFixture fixture = fixture(options(4), PhysicalTypeId.INT64)) {
      HashTable.WorkerPartitions worker =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      long before = governor.outstandingBytes();
      worker.openDirectory(64);
      long directory = worker.directoryBytes();
      assertTrue(directory >= (64 + 32) * 8, "slots and handles: " + directory);
      assertEquals(before + directory, governor.outstandingBytes());
      fixture.findOrAppend(worker, rows(640, i -> new Object[] {(long) i}), 0);
      assertEquals(directory, worker.directoryBytes());
      assertEquals(640, worker.appendedEntries());
      long chunks = 0;
      for (int p = 0; p < 16; p++) {
        chunks += worker.bytes(p);
      }
      assertEquals(before + directory + chunks, governor.outstandingBytes(), "only chunks grew");
      worker.closeDirectory();
      assertEquals(before + chunks, governor.outstandingBytes());
      worker.close();
    }
  }

  /**
   * The rounded allocation of a directory of {@code slots} slots and half as many handles, each
   * with the one key word of an {@code INT64} key.
   */
  private static long directoryAllocation(int slots) {
    return MemorySizes.roundedAllocationBytes((slots + slots / 2L * 2) * Long.BYTES);
  }

  @Test
  void fewGroupsKeepASmallDirectoryAtTheDefaultCapacity() {
    try (HashTableFixture fixture = fixture(options(4), PhysicalTypeId.INT64)) {
      int maxSlots = ExecutionOptions.withThreads(1).aggregateDirectorySlots();
      HashTable.WorkerPartitions worker =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      worker.openDirectory(maxSlots);
      // Four full batches into ten groups.
      Object[][] rows = rows(4 * TestPlans.capacity(), i -> new Object[] {(long) (i % 10)});
      long[] handles = fixture.findOrAppend(worker, rows, 0);
      assertEquals(10, assertHandlesFollowKeys(rows, handles));
      assertEquals(10, worker.appendedEntries());
      assertEquals(0, worker.resets());
      long initial = directoryAllocation(HashTable.INITIAL_DIRECTORY_SLOTS);
      assertTrue(
          worker.directoryBytes() <= initial,
          "directory " + worker.directoryBytes() + " bytes, initial size " + initial);
      assertTrue(initial * 16 <= directoryAllocation(maxSlots), "far below the default capacity");
      worker.close();
    }
  }

  @Test
  void growthKeepsEveryEntryAndIsNotAReset() {
    try (HashTableFixture fixture = fixture(options(4), PhysicalTypeId.INT64)) {
      int maxSlots = ExecutionOptions.withThreads(1).aggregateDirectorySlots();
      int groups = 5000;
      assertTrue(groups > HashTable.INITIAL_DIRECTORY_SLOTS / 2 && groups < maxSlots / 2);
      HashTable.WorkerPartitions worker =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      long before = governor.outstandingBytes();
      worker.openDirectory(maxSlots);
      Object[][] rows = rows(3 * groups, i -> new Object[] {(long) (i % groups)});
      long[] handles = fixture.findOrAppend(worker, rows, 0);
      assertEquals(groups, assertHandlesFollowKeys(rows, handles));
      assertEquals(groups, worker.appendedEntries());
      assertEquals(groups, worker.entriesSinceReset());
      assertEquals(0, worker.resets());
      // 5 000 entries pass half of 8 192 slots: four doublings from the initial 1 024.
      assertEquals(directoryAllocation(16_384), worker.directoryBytes());
      long chunks = 0;
      for (int p = 0; p < 16; p++) {
        chunks += worker.bytes(p);
      }
      assertEquals(
          before + worker.directoryBytes() + chunks,
          governor.outstandingBytes(),
          "replaced directories are released");
      worker.close();
    }
  }

  @Test
  void growingWithinOneCallMatchesADirectoryOpenedAtTheMaximum() {
    try (HashTableFixture fixture = fixture(options(2), PhysicalTypeId.INT64)) {
      int maxSlots = 1 << 12;
      // One batch whose 1 500 distinct keys cross the half-full point at 8, 16, ..., 1 024 entries.
      Object[][] rows =
          rows(TestPlans.capacity(), i -> new Object[] {(long) ((i * 7919L) % 1500) * 31});
      HashTable.WorkerPartitions growing =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      growing.openDirectory(16, maxSlots);
      long[] grown = fixture.findOrAppend(growing, rows, 0);
      HashTable.WorkerPartitions fixed =
          fixture.table.openPartitions(governor, 1, 0, TestPlans.capacity());
      fixed.openDirectory(maxSlots, maxSlots);
      long[] expected = fixture.findOrAppend(fixed, rows, 0);
      assertEquals(1500, assertHandlesFollowKeys(rows, grown));
      assertArrayEquals(expected, grown);
      assertEquals(0, growing.resets());
      assertEquals(fixed.appendedEntries(), growing.appendedEntries());
      assertEquals(fixed.directoryBytes(), growing.directoryBytes());
      for (int i = 0; i < rows.length; i++) {
        long handle = grown[i];
        long local = handle & fixture.table.chunkMask;
        assertEquals(
            fixed.keys(handle).getFixed(local, 0), growing.keys(handle).getFixed(local, 0));
        int p = (int) (handle >>> 48);
        int c = (int) ((handle & HashTable.REFERENCE_MASK) >>> fixture.table.chunkShift);
        assertEquals(
            fixed.payloads(p, c).getFixed(local, 0),
            growing.payloads(p, c).getFixed(local, 0),
            "row " + i);
      }
      growing.close();
      fixed.close();
    }
  }

  @Test
  void finalizeRunsListsWorkerThenAppendOrderBuildsNoDirectoryAndReleasesPartitions() {
    try (HashTableFixture fixture = fixture(options(2), PhysicalTypeId.INT64)) {
      for (int w = 0; w < 2; w++) {
        HashTable.WorkerPartitions worker =
            fixture.table.openPartitions(governor, w, 0, TestPlans.capacity());
        worker.openDirectory(16);
        fixture.findOrAppend(worker, rows(300, i -> new Object[] {(long) (i % 150)}), w * 1000L);
        worker.closeDirectory();
        fixture.table.publish(w, worker);
      }
      fixture.table.finalizeRuns();
      assertEquals(HashTable.Variant.RUNS, fixture.table.variant());
      long entries = 0;
      for (int p = 0; p < 4; p++) {
        long previous = Long.MIN_VALUE;
        for (int c = 0; c < fixture.table.chunkCount(p); c++) {
          for (long local = 0; local < fixture.table.chunkRows(p, c); local++) {
            long number = fixture.table.chunkPayloads(p, c).getFixed(local, 0);
            assertTrue(number > previous, "worker order, then append order: " + number);
            previous = number;
            entries++;
          }
        }
      }
      assertEquals(fixture.table.rows(), entries);
      // No directory: the partition holds only its chunks; releasing it returns their bytes.
      for (int p = 0; p < 4; p++) {
        long bytes = fixture.table.partitionBytes(p);
        assertTrue(bytes > 0);
        long outstanding = governor.outstandingBytes();
        fixture.table.releasePartition(p);
        assertEquals(outstanding - bytes, governor.outstandingBytes(), "partition " + p);
        assertEquals(0, fixture.table.partitionBytes(p));
      }
    }
  }
}
