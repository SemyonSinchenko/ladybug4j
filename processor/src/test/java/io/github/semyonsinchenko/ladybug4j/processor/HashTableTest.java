package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * The hash-table core on its own: key types, native hashing and equality, duplicates and forced
 * collisions, null modes, hash partitioning, per-worker build and per-partition merge, 64-bit
 * references, state slots, and the direct and chained variants, and the ported join table tests.
 */
class HashTableTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());

  static ExecutionOptions options(int partitionBits, int chunkShift, boolean direct) {
    return ExecutionOptions.withThreads(4)
        .withHashPartitionBits(partitionBits)
        .withJoinChunkShift(chunkShift)
        .withDirectJoin(direct);
  }

  private HashTableFixture fixture(ExecutionOptions options, PhysicalTypeId... types) {
    return new HashTableFixture(governor, options, types);
  }

  private HashTableFixture fixture(
      ExecutionOptions options, KeyEquality equality, PhysicalTypeId... types) {
    return new HashTableFixture(
        governor, options, List.of(types), equality, 0, HashTable.NO_ROW_LIMIT, false);
  }

  static Object[][] rows(Object... singleKeys) {
    Object[][] rows = new Object[singleKeys.length][];
    for (int i = 0; i < singleKeys.length; i++) {
      rows[i] = new Object[] {singleKeys[i]};
    }
    return rows;
  }

  static long[] id(long tableId, long offset) {
    return new long[] {tableId, offset};
  }

  static Object[][] ids(long tableId, long from, int count, long step) {
    Object[][] rows = new Object[count][];
    for (int i = 0; i < count; i++) {
      rows[i] = new Object[] {id(tableId, from + i * step)};
    }
    return rows;
  }

  private static List<Long> numbers(long... values) {
    List<Long> out = new ArrayList<>();
    for (long value : values) {
      out.add(value);
    }
    return out;
  }

  // ---------------------------------------------------------------------------------------------
  // Key types, hashing, and equality.

  @Test
  void anUnsupportedKeyTypeFailsBeforeAnyAllocation() {
    try (HashTableFixture fixture = fixture(options(4, 14, true), PhysicalTypeId.INT64)) {
      MemoryMetrics.Snapshot before = governor.metrics().snapshot();
      int children = fixture.scope.children().size();
      List<LogicalType> rejected = new ArrayList<>();
      Set<PhysicalTypeId> rejectedPhysical = new HashSet<>();
      for (LogicalTypeId id : LogicalTypeId.values()) {
        LogicalType type = HashTable.keyTypeOf(id);
        if (type != null && KeyType.ofOrNull(type.physicalType()) == null) {
          rejected.add(type);
          rejectedPhysical.add(type.physicalType());
        }
      }
      // Nested keys whose complete schema holds an unsupported descendant.
      LogicalType json = LogicalType.of(LogicalTypeId.POINTER);
      rejected.add(LogicalType.list(json));
      rejected.add(LogicalType.array(json, 2));
      rejected.add(LogicalType.struct(List.of()));
      rejected.add(LogicalType.list(LogicalType.struct(List.of())));
      rejected.add(
          LogicalType.struct(
              List.of(
                  new LogicalType.StructField("a", LogicalType.INT64),
                  new LogicalType.StructField("n", LogicalType.NODE))));
      rejected.add(LogicalType.list(LogicalType.REL));
      rejected.add(
          LogicalType.union(
              List.of(
                  new LogicalType.StructField("a", LogicalType.INT64),
                  new LogicalType.StructField("b", json))));
      rejected.add(LogicalType.map(LogicalType.STRING, json));
      for (LogicalType type : rejected) {
        assertEquals(null, KeyShape.ofOrNull(type), "KeyShape rejects " + type);
        QueryExecutionException failure =
            assertThrows(
                QueryExecutionException.class,
                () -> table(fixture, List.of(LogicalType.INT64, type)),
                type.toString());
        assertEquals("LBJ-processor-hash-table", failure.diagnosticId());
        assertTrue(failure.getMessage().contains(type.toString()), failure.getMessage());
      }
      // A key known only by an ID that needs parameters has no complete schema.
      List<LogicalType> missing = new ArrayList<>();
      missing.add(HashTable.keyTypeOf(LogicalTypeId.LIST));
      QueryExecutionException failure =
          assertThrows(QueryExecutionException.class, () -> table(fixture, missing));
      assertEquals("LBJ-processor-hash-table", failure.diagnosticId());
      for (PhysicalTypeId type : PhysicalTypeId.values()) {
        if (KeyType.ofOrNull(type) == null && rejectedPhysical.contains(type)) {
          assertThrows(IllegalArgumentException.class, () -> KeyType.of(type), type.name());
        }
      }
      // The table accepts exactly the key types: every KeyType and nested schemas of them.
      int admitted = 0;
      for (KeyType key : KeyType.values()) {
        admitted++;
        LogicalType type = KeyShape.scalar(key.physicalType()).type();
        assertDoesNotThrow(() -> table(fixture, List.of(type)), type.toString());
      }
      assertEquals(
          16, admitted, "every key type, INT128, UINT128 and INTERVAL included, is admitted");
      for (LogicalType type : NestedKeyTypes.ALL) {
        assertDoesNotThrow(() -> table(fixture, List.of(type)), type.toString());
      }
      MemoryMetrics.Snapshot after = governor.metrics().snapshot();
      assertEquals(before.ownersAllocated(), after.ownersAllocated());
      assertEquals(before.currentBytes(), after.currentBytes());
      assertEquals(children, fixture.scope.children().size(), "no scope was created");
    }
  }

  private static HashTable table(HashTableFixture fixture, List<LogicalType> keys) {
    return new HashTable(
        9,
        fixture.context,
        keys,
        List.of(),
        List.of(),
        0,
        false,
        KeyEquality.JOIN,
        false,
        true,
        HashTable.NO_ROW_LIMIT);
  }

  @Test
  void aMultiColumnMixedTypeKeyMatchesOnlyWhenEveryColumnIsEqual() {
    try (HashTableFixture fixture =
        fixture(
            options(4, 14, true),
            PhysicalTypeId.INT64,
            PhysicalTypeId.STRING,
            PhysicalTypeId.INTERNAL_ID)) {
      List<Object[]> rows = new ArrayList<>();
      for (int i = 0; i < 600; i++) {
        rows.add(new Object[] {(long) (i % 5), "s" + (i % 7), id(i % 2, i % 3)});
      }
      fixture.publish(0, rows.toArray(Object[][]::new), 0);
      fixture.table.finalizeState();
      assertSame(HashTable.Variant.CHAINED, fixture.table.variant());
      for (long a = 0; a < 6; a++) {
        for (int b = 0; b < 8; b++) {
          for (long c = 0; c < 3; c++) {
            List<Long> expected = new ArrayList<>();
            for (int i = 0; i < rows.size(); i++) {
              if (i % 5 == a && i % 7 == b && i % 2 == c % 2 && i % 3 == c) {
                expected.add((long) i);
              }
            }
            assertEquals(expected, fixture.lookup(a, "s" + b, id(c % 2, c)), a + " " + b + " " + c);
          }
        }
      }
    }
  }

  /** Per type: distinct values including both boundaries, each stored once, twice, or thrice. */
  @Test
  void everyExecutionKeyTypeMatchesExactlyTheEqualEntries() {
    Map<PhysicalTypeId, Object[]> values = new TreeMap<>();
    values.put(PhysicalTypeId.BOOL, new Object[] {true, false});
    values.put(PhysicalTypeId.INT8, longs(-128, 127, 0, -1, 5));
    values.put(PhysicalTypeId.UINT8, longs(0, 255, 128, 1));
    values.put(PhysicalTypeId.INT16, longs(Short.MIN_VALUE, Short.MAX_VALUE, 0, -1, 300));
    values.put(PhysicalTypeId.UINT16, longs(0, 65535, 32768, 1));
    values.put(PhysicalTypeId.INT32, longs(Integer.MIN_VALUE, Integer.MAX_VALUE, 0, -1, 7));
    values.put(PhysicalTypeId.UINT32, longs(0, 0xFFFF_FFFFL, 0x8000_0000L, 1));
    values.put(PhysicalTypeId.INT64, longs(Long.MIN_VALUE, Long.MAX_VALUE, 0, -1, 9));
    values.put(PhysicalTypeId.UINT64, longs(0, -1, Long.MIN_VALUE, 1));
    values.put(
        PhysicalTypeId.FLOAT,
        new Object[] {-Double.MAX_VALUE, 1.5, 0.0, -1.0, (double) Float.MAX_VALUE, 1e-40});
    values.put(
        PhysicalTypeId.DOUBLE,
        new Object[] {-Double.MAX_VALUE, Double.MAX_VALUE, 0.0, -2.5, Double.MIN_VALUE});
    values.put(PhysicalTypeId.STRING, new Object[] {"", "a", "abcdefgh", "abcdefghi", "é"});
    values.put(
        PhysicalTypeId.INTERNAL_ID,
        new Object[] {id(0, 0), id(1, 0), id(0, 1), id(-1, Long.MAX_VALUE)});
    Map<PhysicalTypeId, Object> absent = new HashMap<>();
    absent.put(PhysicalTypeId.BOOL, null);
    absent.put(PhysicalTypeId.INT8, 3L);
    absent.put(PhysicalTypeId.UINT8, 2L);
    absent.put(PhysicalTypeId.INT16, 2L);
    absent.put(PhysicalTypeId.UINT16, 2L);
    absent.put(PhysicalTypeId.INT32, 2L);
    absent.put(PhysicalTypeId.UINT32, 2L);
    absent.put(PhysicalTypeId.INT64, 2L);
    absent.put(PhysicalTypeId.UINT64, 2L);
    absent.put(PhysicalTypeId.FLOAT, 2.0);
    absent.put(PhysicalTypeId.DOUBLE, 2.0);
    absent.put(PhysicalTypeId.STRING, "abcdefgi");
    absent.put(PhysicalTypeId.INTERNAL_ID, id(1, 1));
    assertEquals(13, values.size(), "every type execution can hold");
    for (Map.Entry<PhysicalTypeId, Object[]> type : values.entrySet()) {
      Object[] distinct = type.getValue();
      List<Object> stored = new ArrayList<>();
      List<Integer> valueOf = new ArrayList<>();
      for (int v = 0; v < distinct.length; v++) {
        for (int copy = 0; copy <= v % 3; copy++) {
          stored.add(distinct[v]);
          valueOf.add(v);
        }
      }
      try (HashTableFixture fixture = fixture(options(4, 14, false), type.getKey())) {
        fixture.publish(0, rows(stored.toArray()), 0);
        fixture.table.finalizeState();
        for (int v = 0; v < distinct.length; v++) {
          List<Long> expected = new ArrayList<>();
          for (int i = 0; i < stored.size(); i++) {
            if (valueOf.get(i) == v) {
              expected.add((long) i);
            }
          }
          assertEquals(expected, fixture.lookup(distinct[v]), type.getKey() + " value " + v);
        }
        if (absent.get(type.getKey()) != null) {
          assertEquals(List.of(), fixture.lookup(absent.get(type.getKey())), type.getKey() + "");
        }
      }
    }
  }

  private static Object[] longs(long... values) {
    Object[] out = new Object[values.length];
    for (int i = 0; i < values.length; i++) {
      out[i] = values[i];
    }
    return out;
  }

  @Test
  void floatingPointKeysFollowIeeeEquality() {
    for (PhysicalTypeId type : new PhysicalTypeId[] {PhysicalTypeId.DOUBLE, PhysicalTypeId.FLOAT}) {
      try (HashTableFixture fixture = fixture(options(4, 14, false), type)) {
        fixture.publish(0, rows(0.0, Double.NaN), 0);
        fixture.table.finalizeState();
        assertEquals(numbers(0), fixture.lookup(-0.0), type + " -0.0 matches 0.0");
        assertEquals(numbers(0), fixture.lookup(0.0), type.name());
        assertEquals(List.of(), fixture.lookup(Double.NaN), type + " NaN matches nothing");
        // Join equality stays IEEE for every NaN, though all NaNs hash alike.
        for (long bits : new long[] {0xfff8_0000_0000_0000L, 0x7ff0_0000_dead_beefL}) {
          double nan = Double.longBitsToDouble(bits);
          assertEquals(List.of(), fixture.lookup(nan), type + " NaN matches nothing");
          assertEquals(fixture.hashOf(Double.NaN), fixture.hashOf(nan), type + " one NaN hash");
        }
        assertEquals(
            HashDefinitions.hashInteger(0), fixture.hashOf(-0.0), "signed zero hashes as 0");
      }
    }
  }

  /**
   * A grouping table makes every NaN one key, of any sign and payload, with one hash, and stores
   * each NaN key as the canonical NaN; signed zeros stay equal. The join table above keeps IEEE
   * equality.
   */
  @Test
  void groupingTablesMakeEveryNaNOneKeyStoredAsTheCanonicalNaN() {
    double negativeNaN = Double.longBitsToDouble(0xfff8_0000_0000_0000L);
    double payloadNaN = Double.longBitsToDouble(0x7ff0_0000_dead_beefL);
    for (PhysicalTypeId type : new PhysicalTypeId[] {PhysicalTypeId.DOUBLE, PhysicalTypeId.FLOAT}) {
      try (HashTableFixture fixture = fixture(options(4, 14, false), KeyEquality.GROUPING, type)) {
        fixture.publish(0, rows(0.0, Double.NaN, negativeNaN, payloadNaN, 1.5), 0);
        fixture.table.finalizeState();
        assertEquals(numbers(0), fixture.lookup(-0.0), type + " -0.0 matches 0.0");
        for (double nan : new double[] {Double.NaN, negativeNaN, payloadNaN}) {
          assertEquals(numbers(1, 2, 3), fixture.lookup(nan), type + " every NaN is one key");
          assertEquals(fixture.hashOf(Double.NaN), fixture.hashOf(nan), type + " one NaN hash");
        }
        assertEquals(numbers(4), fixture.lookup(1.5), type.name());
        for (long entry : fixture.entries(Double.NaN)) {
          MemorySegment values = fixture.table.keys(entry).values(0);
          long local = fixture.table.localRow(entry);
          if (type == PhysicalTypeId.DOUBLE) {
            assertEquals(
                0x7ff8_0000_0000_0000L,
                values.get(ValueLayout.JAVA_LONG_UNALIGNED, local << 3),
                "canonical DOUBLE NaN");
          } else {
            assertEquals(
                0x7fc0_0000,
                values.get(ValueLayout.JAVA_INT_UNALIGNED, local << 2),
                "canonical FLOAT NaN");
          }
        }
      }
    }
  }

  @Test
  void aForcedConstantHashStillReturnsExactlyTheEqualEntries() {
    try (HashTableFixture fixture =
        fixture(options(4, 8, false), PhysicalTypeId.INT64, PhysicalTypeId.STRING)) {
      fixture.forcedHash = 0x0123_4567_89ab_cdefL;
      List<Object[]> rows = new ArrayList<>();
      for (int i = 0; i < 700; i++) {
        rows.add(new Object[] {(long) (i % 10), i % 4 == 0 ? "x" : "y"});
      }
      fixture.publish(0, rows.subList(0, 350).toArray(Object[][]::new), 0);
      fixture.publish(1, rows.subList(350, 700).toArray(Object[][]::new), 350);
      fixture.table.finalizeState();
      for (long a = 0; a < 10; a++) {
        for (String b : new String[] {"x", "y"}) {
          List<Long> expected = new ArrayList<>();
          for (int i = 0; i < rows.size(); i++) {
            if (i % 10 == a && (i % 4 == 0 ? "x" : "y").equals(b)) {
              expected.add((long) i);
            }
          }
          assertEquals(expected, fixture.lookup(a, b), a + b);
        }
      }
      assertEquals(List.of(), fixture.lookup(11L, "x"), "an absent key reports no match");
      assertEquals(List.of(), fixture.lookup(1L, "z"));
    }
  }

  @Test
  void threeEntriesWithOneKeyReturnAllThreePayloads() {
    try (HashTableFixture fixture = fixture(options(4, 14, false), PhysicalTypeId.STRING)) {
      fixture.publish(0, rows("k", "other", "k", "k"), 10);
      fixture.table.finalizeState();
      assertEquals(numbers(10, 12, 13), fixture.lookup("k"));
    }
  }

  @Test
  void skippedNullKeysAreNotStoredAndANullProbeMatchesNothing() {
    try (HashTableFixture fixture =
        fixture(options(4, 14, false), PhysicalTypeId.INT64, PhysicalTypeId.STRING)) {
      fixture.publish(
          0, new Object[][] {{1L, "a"}, {null, "a"}, {1L, null}, {null, null}, {2L, "b"}}, 0);
      fixture.table.finalizeState();
      assertEquals(2, fixture.table.rows(), "only tuples without a null key are stored");
      assertEquals(numbers(0), fixture.lookup(1L, "a"));
      assertEquals(List.of(), fixture.lookup(null, "a"));
      assertEquals(List.of(), fixture.lookup(null, null));
    }
  }

  @Test
  void equalNullKeysMatchEachOtherAndNothingElse() {
    try (HashTableFixture fixture =
        fixture(options(4, 14, false), KeyEquality.GROUPING, PhysicalTypeId.INT32)) {
      fixture.publish(0, rows(null, 0L, null, 5L), 0);
      fixture.table.finalizeState();
      assertEquals(4, fixture.table.rows());
      assertEquals(numbers(0, 2), fixture.lookup((Object) null));
      assertEquals(numbers(1), fixture.lookup(0L), "a null never equals a value");
      assertEquals(NativeFormat.HASH_NULL, fixture.hashOf((Object) null));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Partitioning, workers, and the merge.

  @Test
  void equalKeysFromSeveralWorkersLandInOnePartition() {
    try (HashTableFixture fixture = fixture(options(4, 14, false), PhysicalTypeId.INT64)) {
      List<HashTable.WorkerPartitions> workers = new ArrayList<>();
      for (int w = 0; w < 3; w++) {
        workers.add(fixture.append(w, rows(7L, 7L, 7L, 7L), w * 10L));
      }
      int partition = fixture.table.partitionOf(fixture.hashOf(7L));
      for (HashTable.WorkerPartitions worker : workers) {
        for (int p = 0; p < fixture.table.partitionCount(); p++) {
          assertEquals(p == partition ? 4 : 0, worker.rows(p), "partition " + p);
          if (p != partition) {
            assertEquals(0, worker.bytes(p), "an empty partition holds no memory");
          }
        }
      }
      for (int w = 0; w < 3; w++) {
        fixture.table.publish(w, workers.get(w));
      }
      fixture.table.finalizeState();
      assertEquals(numbers(0, 1, 2, 3, 10, 11, 12, 13, 20, 21, 22, 23), fixture.lookup(7L));
      for (int p = 0; p < fixture.table.partitionCount(); p++) {
        assertEquals(p == partition, fixture.table.partitionBytes(p) > 0, "partition " + p);
      }
    }
  }

  @Test
  void aForcedSkewLeavesOtherPartitionsEmptyAndLookupsUnchanged() {
    Object[][] rows = new Object[2000][];
    for (int i = 0; i < rows.length; i++) {
      rows[i] = new Object[] {(long) (i % 300)};
    }
    Map<Long, List<Long>> spread = lookups(options(4, 10, false), null, rows);
    Map<Long, List<Long>> skewed = lookups(options(4, 10, false), 0x0050_0000_0000_0003L, rows);
    assertEquals(spread, skewed);
    try (HashTableFixture fixture = fixture(options(4, 10, false), PhysicalTypeId.INT64)) {
      fixture.forcedHash = 0x0050_0000_0000_0003L;
      fixture.publish(0, rows, 0);
      fixture.table.finalizeState();
      for (int p = 0; p < 16; p++) {
        assertEquals(p == 5, fixture.table.partitionBytes(p) > 0, "partition " + p);
      }
    }
  }

  @Test
  void thePartitionCountDoesNotChangeAnyLookup() {
    Object[][] rows = new Object[5000][];
    for (int i = 0; i < rows.length; i++) {
      rows[i] = new Object[] {(long) (i * 7 % 1300)};
    }
    Map<Long, List<Long>> one = lookups(options(0, 14, false), null, rows);
    assertEquals(one, lookups(options(4, 14, false), null, rows));
    assertEquals(one, lookups(options(8, 9, false), null, rows));
  }

  /** Lookups of every key in {@code [0, 1400)}, built by one worker. */
  private Map<Long, List<Long>> lookups(ExecutionOptions options, Long forced, Object[][] rows) {
    try (HashTableFixture fixture = fixture(options, PhysicalTypeId.INT64)) {
      fixture.forcedHash = forced;
      fixture.publish(0, rows, 0);
      fixture.table.finalizeState();
      Map<Long, List<Long>> out = new TreeMap<>();
      for (long key = 0; key < 1400; key++) {
        out.put(key, fixture.lookup(key));
      }
      return out;
    }
  }

  @Test
  void fourWorkersFindTheSameEntriesAsOne() {
    Object[][] rows = new Object[4000][];
    for (int i = 0; i < rows.length; i++) {
      // Keys 0-999 overlap between workers; keys 1000 and up are disjoint per worker.
      rows[i] = new Object[] {"k" + (i % 2 == 0 ? i % 1000 : 1000 + i)};
    }
    List<List<Long>> single = new ArrayList<>();
    List<List<Long>> four = new ArrayList<>();
    try (HashTableFixture fixture = fixture(options(4, 9, false), PhysicalTypeId.STRING)) {
      fixture.publish(0, rows, 0);
      fixture.table.finalizeState();
      for (int key = 0; key < 5000; key++) {
        single.add(fixture.lookup("k" + key));
      }
    }
    try (HashTableFixture fixture = fixture(options(4, 9, false), PhysicalTypeId.STRING)) {
      for (int w = 0; w < 4; w++) {
        Object[][] part = java.util.Arrays.copyOfRange(rows, w * 1000, (w + 1) * 1000);
        fixture.publish(3 - w, part, w * 1000L);
      }
      fixture.table.finalizeState();
      for (int key = 0; key < 5000; key++) {
        four.add(fixture.lookup("k" + key));
      }
    }
    assertEquals(single, four);
    assertEquals(4000, single.stream().mapToInt(List::size).sum());
  }

  @Test
  void theMergeCopiesNothing() {
    try (HashTableFixture fixture = fixture(options(4, 9, false), PhysicalTypeId.INT64)) {
      for (int w = 0; w < 4; w++) {
        Object[][] rows = new Object[3000][];
        for (int i = 0; i < rows.length; i++) {
          rows[i] = new Object[] {(long) (i % 500)};
        }
        fixture.publish(w, rows, w * 3000L);
      }
      long copied = governor.metrics().snapshot().totalCopiedBytes();
      fixture.table.finalizeState();
      assertEquals(copied, governor.metrics().snapshot().totalCopiedBytes());
      assertEquals(24, fixture.lookup(3L).size());
    }
  }

  @Test
  void aListGroupIsStoredOncePerReceivingPartition() {
    try (HashTableFixture fixture = fixture(options(4, 14, false), PhysicalTypeId.INT64)) {
      HashTable table =
          new HashTable(
              0,
              fixture.context,
              List.of(LogicalType.INT64),
              List.of(),
              List.of(List.of(HashTableFixture.ID_PAYLOAD)),
              0,
              false,
              KeyEquality.JOIN,
              false,
              true,
              HashTable.NO_ROW_LIMIT);
      try {
        Object[][] rows = new Object[64][];
        for (int i = 0; i < rows.length; i++) {
          rows[i] = new Object[] {(long) i};
        }
        int[] tuples = new int[64];
        int[] listRows = new int[10];
        for (int i = 0; i < tuples.length; i++) {
          tuples[i] = i;
        }
        for (int i = 0; i < listRows.length; i++) {
          listRows[i] = i;
        }
        // Unflat key: every partition that receives a tuple stores the 10 list rows once.
        HashTable.WorkerPartitions unflat = table.openPartitions(governor, 0, 0, 64);
        VectorView[] keys = fixture.load(rows, 0, 64);
        Set<Integer> receiving = new HashSet<>();
        for (int i = 0; i < 64; i++) {
          receiving.add(table.partitionOf(fixture.hashes.view().getLong(i)));
        }
        appendWithList(unflat, keys, new int[] {-1}, fixture, tuples, listRows);
        assertTrue(receiving.size() > 1, "the batch spans partitions");
        for (int p = 0; p < 16; p++) {
          assertEquals(receiving.contains(p) ? 10 : 0, unflat.listRows(p, 0), "partition " + p);
        }
        // Flat key: the whole batch goes to the key's partition, one copy.
        HashTable.WorkerPartitions flat = table.openPartitions(governor, 1, 0, 64);
        keys = fixture.load(rows, 0, 64);
        long flatHash = fixture.hashes.view().getLong(0);
        VectorView hashWrite = fixture.hashes.openWriteView(0, 64);
        for (int i = 0; i < 64; i++) {
          hashWrite.setLong(i, flatHash);
        }
        appendWithList(flat, keys, new int[] {0}, fixture, tuples, listRows);
        long total = 0;
        for (int p = 0; p < 16; p++) {
          total += flat.listRows(p, 0);
        }
        assertEquals(10, total);
        assertEquals(10, flat.listRows(table.partitionOf(flatHash), 0));
        table.publish(0, unflat);
        table.publish(1, flat);
        table.finalizeState();
        assertEquals(128, table.rows());
      } finally {
        table.close();
      }
    }
  }

  private static void appendWithList(
      HashTable.WorkerPartitions partitions,
      VectorView[] keys,
      int[] keyFlat,
      HashTableFixture fixture,
      int[] tuples,
      int[] listRows) {
    VectorView idView = fixture.ids.openWriteView(0, 64);
    for (int i = 0; i < 64; i++) {
      idView.setLong(i, 100 + i);
    }
    partitions.append(
        keys,
        keyFlat,
        fixture.hashes.view(),
        new VectorView[0],
        new int[0],
        tuples,
        tuples.length,
        new VectorView[][] {{fixture.ids.view()}},
        new int[][] {listRows},
        new int[] {listRows.length},
        1);
  }

  // ---------------------------------------------------------------------------------------------
  // References, limits, and state.

  @Test
  void referencesPastTheThirtyTwoBitRangeResolveToTheirEntries() {
    try (HashTableFixture fixture = fixture(options(0, 31, false), PhysicalTypeId.INT64)) {
      Object[][] rows = new Object[1500][];
      for (int i = 0; i < rows.length; i++) {
        rows[i] = new Object[] {(long) i};
      }
      fixture.publish(0, rows, 0);
      fixture.table.finalizeState();
      int beyond = 0;
      for (long key = 0; key < rows.length; key++) {
        List<Long> entries = fixture.entries(key);
        assertEquals(1, entries.size());
        long reference = entries.getFirst() & HashTable.REFERENCE_MASK;
        beyond += reference > (1L << 31) ? 1 : 0;
        assertEquals(numbers(key), fixture.lookup(key));
      }
      // Chunk 0 holds references below 2^31, every later chunk references of 2^31 and up.
      int firstChunk = fixture.table.nextChunkCapacity(0);
      assertTrue(firstChunk < 1500, "the rows span several chunks");
      assertEquals(1500 - firstChunk - 1, beyond);
    }
  }

  @Test
  void exceedingTheReferenceSpaceFailsBeforeTheDirectoryAndReleasesEverything() {
    long owners = governor.metrics().snapshot().ownersAllocated();
    HashTableFixture fixture = fixture(options(0, 46, false), PhysicalTypeId.INT64);
    // Shift 46 leaves room for four chunks.
    int fourChunks = fixture.rowsOpeningChunk(5) - 1;
    Object[][] fits = new Object[fourChunks][];
    for (int i = 0; i < fits.length; i++) {
      fits[i] = new Object[] {(long) i};
    }
    try (HashTableFixture ok = fixture(options(0, 46, false), PhysicalTypeId.INT64)) {
      ok.publish(0, fits, 0);
      ok.table.finalizeState();
      assertEquals(numbers(fourChunks - 1), ok.lookup((long) fourChunks - 1));
    }
    Object[][] rows = new Object[fourChunks + 1][];
    for (int i = 0; i < rows.length; i++) {
      rows[i] = new Object[] {(long) i};
    }
    fixture.publish(0, rows, 0);
    QueryExecutionException failure =
        assertThrows(QueryExecutionException.class, fixture.table::finalizeState);
    assertEquals(QueryExecutionException.JOIN_ROW_LIMIT, failure.diagnosticId());
    assertTrue(
        failure.getMessage().contains((fourChunks + 1) + " rows in 5 chunks"),
        failure.getMessage());
    assertTrue(failure.getMessage().contains("2^48"), failure.getMessage());
    fixture.table.close();
    JoinTestPlans.assertScopesReleased(fixture.scope);
    fixture.close();
    MemoryMetrics.Snapshot metrics = governor.metrics().snapshot();
    assertTrue(metrics.ownersAllocated() > owners);
    assertEquals(metrics.ownersAllocated(), metrics.ownersReleased(), "owners released once");
    assertEquals(metrics.leasesRetained(), metrics.leasesReleased(), "leases released once");
  }

  @Test
  void theRowLimitFailsBeforeTheDirectoryAndCleanupReleasesEverything() {
    HashTableFixture fixture =
        new HashTableFixture(
            governor,
            options(4, 14, true),
            List.of(PhysicalTypeId.INTERNAL_ID),
            KeyEquality.JOIN,
            0,
            5,
            false);
    fixture.publish(0, ids(1, 0, 10, 1), 0);
    QueryExecutionException failure =
        assertThrows(QueryExecutionException.class, fixture.table::finalizeState);
    assertEquals(QueryExecutionException.JOIN_ROW_LIMIT, failure.diagnosticId());
    assertTrue(failure.getMessage().contains("10 rows"), failure.getMessage());
    assertTrue(failure.getMessage().contains("limit is 5"), failure.getMessage());
    fixture.table.close();
    JoinTestPlans.assertScopesReleased(fixture.scope);
    fixture.close();
    MemoryMetrics.Snapshot metrics = governor.metrics().snapshot();
    assertEquals(metrics.ownersAllocated(), metrics.ownersReleased(), "owners released once");
    assertEquals(metrics.leasesRetained(), metrics.leasesReleased(), "leases released once");
    assertEquals(0, metrics.leasesOutstanding());
  }

  /**
   * Two workers write eight bytes of state for their even-numbered entries before the merge; after
   * it every entry reads its own state, and unwritten state reads zero.
   */
  @Test
  void stateWrittenByTwoWorkersSurvivesTheMerge() {
    try (HashTableFixture fixture =
        new HashTableFixture(
            governor,
            options(4, 9, false),
            List.of(PhysicalTypeId.INT64),
            KeyEquality.JOIN,
            8,
            HashTable.NO_ROW_LIMIT,
            false)) {
      for (int w = 0; w < 2; w++) {
        Object[][] rows = new Object[1200][];
        for (int i = 0; i < rows.length; i++) {
          rows[i] = new Object[] {(long) (i % 400)};
        }
        HashTable.WorkerPartitions worker = fixture.append(w, rows, w * 1200L);
        for (int p = 0; p < 16; p++) {
          for (int c = 0; c < worker.chunkCount(p); c++) {
            MemorySegment state = worker.stateSlice(p, c);
            RowBuffer payloads = worker.payloads(p, c);
            for (int local = 0; local < worker.chunkRows(p, c); local++) {
              long number = payloads.getFixed(local, 0);
              if (number % 2 == 0) {
                state.set(NativeLayouts.LE_LONG, (long) local << 3, ~number);
              }
            }
          }
        }
        fixture.table.publish(w, worker);
      }
      fixture.table.finalizeState();
      int checked = 0;
      for (long key = 0; key < 400; key++) {
        for (long entry : fixture.entries(key)) {
          long number = fixture.table.payloads(entry).getFixed(fixture.table.localRow(entry), 0);
          // One 8-byte state column: the entry is row localRow of the chunk's state area.
          long state =
              fixture
                  .table
                  .stateRegion(entry)
                  .get(
                      NativeLayouts.LE_LONG,
                      fixture.table.stateBase(entry) + (fixture.table.localRow(entry) << 3));
          assertEquals(number % 2 == 0 ? ~number : 0, state, "entry " + number);
          checked++;
        }
      }
      assertEquals(2400, checked);
    }
  }

  @Test
  void aTableWithoutChainLinksOnlyFinalizesAsRuns() {
    try (HashTableFixture fixture = fixture(options(0, 14, false), PhysicalTypeId.INT64)) {
      HashTable runs =
          new HashTable(
              9,
              fixture.context,
              List.of(LogicalType.INT64),
              List.of(),
              List.of(),
              0,
              false,
              KeyEquality.GROUPING,
              false,
              false,
              HashTable.NO_ROW_LIMIT);
      try {
        assertThrows(IllegalStateException.class, runs::finalizeState);
      } finally {
        runs.close();
      }
    }
  }

  @Test
  void zeroStateBytesAllocateNoState() {
    // A 256-row INT64 chunk region is hash plus next only: 256 * 16 bytes.
    assertEquals(256 * 16, HashTable.chunkRegionBytes(256, 0, 0, true));
    assertEquals(256 * (16 + 8), HashTable.chunkRegionBytes(256, 0, 8, true));
    // A table without chain links stores the hash only.
    assertEquals(256 * 8, HashTable.chunkRegionBytes(256, 0, 0, false));
    assertEquals(256 * (8 + 8), HashTable.chunkRegionBytes(256, 0, 8, false));
  }

  // ---------------------------------------------------------------------------------------------
  // The chained directory and the direct variant (ported join-table tests).

  @Test
  void anEmptyBuildFinalizesIntoTheEmptyVariant() {
    try (HashTableFixture fixture = fixture(options(4, 14, true), PhysicalTypeId.INTERNAL_ID)) {
      fixture.publish(0, new Object[0][], 0);
      fixture.table.finalizeState();
      assertEquals(HashTable.Variant.EMPTY, fixture.table.variant());
      assertEquals(List.of(), fixture.lookup((Object) id(1, 1)));
    }
  }

  @Test
  void anAllDuplicateBuildChainsEveryRowLastInFirstOut() {
    try (HashTableFixture fixture = fixture(options(4, 8, true), PhysicalTypeId.INTERNAL_ID)) {
      fixture.publish(0, ids(2, 7, 200, 0), 0);
      fixture.table.finalizeState();
      assertEquals(HashTable.Variant.CHAINED, fixture.table.variant(), "the duplicate fallback");
      List<Long> entries = fixture.entries((Object) id(2, 7));
      assertEquals(200, entries.size());
      List<Long> descending = new ArrayList<>(entries);
      descending.sort((a, b) -> Long.compare(b, a));
      assertEquals(descending, entries, "native insertEntry pushes onto the chain head");
    }
  }

  @Test
  void theTagFilterRejectsOccupiedSlotsWithoutTouchingEntries() {
    try (HashTableFixture fixture = fixture(options(0, 14, false), PhysicalTypeId.INTERNAL_ID)) {
      fixture.publish(0, ids(4, 0, 1000, 1), 0);
      fixture.table.finalizeState();
      int rejected = 0;
      for (long offset = 10_000; offset < 12_000; offset++) {
        long hash = HashDefinitions.hashInternalId(4, offset);
        if (fixture.table.slotWord(hash) != 0 && fixture.table.first(hash) < 0) {
          rejected++;
        }
        assertEquals(List.of(), fixture.lookup((Object) id(4, offset)));
      }
      assertTrue(rejected > 100, "occupied slots rejected by the tag filter: " + rejected);
    }
  }

  @Test
  void equalOffsetsInDifferentTablesStayDistinct() {
    try (HashTableFixture fixture = fixture(options(4, 14, true), PhysicalTypeId.INTERNAL_ID)) {
      Object[][] rows = new Object[200][];
      for (int i = 0; i < 200; i++) {
        rows[i] = new Object[] {id(1 + i % 2, i / 2)};
      }
      fixture.publish(0, rows, 0);
      fixture.table.finalizeState();
      assertEquals(HashTable.Variant.CHAINED, fixture.table.variant(), "a second table chains");
      for (int offset = 0; offset < 100; offset++) {
        for (long tableId : new long[] {1, 2}) {
          List<Long> found = fixture.entries((Object) id(tableId, offset));
          assertEquals(1, found.size());
          assertEquals(tableId, fixture.table.keyTableId(0, found.getFirst()));
        }
        assertEquals(List.of(), fixture.lookup((Object) id(3, offset)));
      }
    }
  }

  @Test
  void finalizeRunsExactlyOnce() {
    try (HashTableFixture fixture = fixture(options(4, 14, true), PhysicalTypeId.INTERNAL_ID)) {
      fixture.publish(0, ids(1, 0, 10, 1), 0);
      fixture.table.finalizeState();
      assertThrows(IllegalStateException.class, fixture.table::finalizeState);
      HashTable.WorkerPartitions late = fixture.table.openPartitions(governor, 1, 0, 1);
      assertThrows(IllegalStateException.class, () -> fixture.table.publish(1, late));
      late.close();
    }
  }

  @Test
  void aDuplicateFailsATableThatNeedsUniqueKeys() {
    for (boolean direct : new boolean[] {true, false}) {
      try (HashTableFixture fixture =
          new HashTableFixture(
              governor,
              options(4, 14, direct),
              List.of(PhysicalTypeId.INTERNAL_ID),
              KeyEquality.JOIN,
              0,
              HashTable.NO_ROW_LIMIT,
              true)) {
        Object[][] rows = ids(1, 0, 50, 1);
        rows[49] = new Object[] {id(1, 17)};
        fixture.publish(0, rows, 0);
        QueryExecutionException failure =
            assertThrows(QueryExecutionException.class, fixture.table::finalizeState);
        assertEquals(QueryExecutionException.JOIN_DUPLICATE_KEY, failure.diagnosticId());
      }
    }
  }

  @Test
  void theDirectVariantIsChosenOnlyForUniqueDenseSingleTableSingleKeyBuilds() {
    assertSame(HashTable.Variant.DIRECT, variantOf(true, 1, ids(1, 100, 500, 1)));
    assertSame(HashTable.Variant.DIRECT, variantOf(true, 1, ids(1, 100, 500, 4)));
    assertSame(HashTable.Variant.CHAINED, variantOf(true, 1, ids(1, 100, 500, 5)), "sparse");
    assertSame(HashTable.Variant.CHAINED, variantOf(false, 1, ids(1, 100, 500, 1)), "off");
    Object[][] duplicate = ids(1, 100, 500, 1);
    duplicate[499] = new Object[] {id(1, 100)};
    assertSame(HashTable.Variant.CHAINED, variantOf(true, 1, duplicate), "first duplicate");
    Object[][] tables = ids(1, 100, 500, 1);
    tables[3] = new Object[] {id(2, 103)};
    assertSame(HashTable.Variant.CHAINED, variantOf(true, 1, tables), "a second table");
    assertSame(HashTable.Variant.CHAINED, variantOf(true, 2, ids(1, 100, 500, 1)), "two keys");
  }

  private HashTable.Variant variantOf(boolean direct, int keyCount, Object[][] rows) {
    PhysicalTypeId[] types = new PhysicalTypeId[keyCount];
    java.util.Arrays.fill(types, PhysicalTypeId.INTERNAL_ID);
    try (HashTableFixture fixture = fixture(options(4, 14, direct), types)) {
      Object[][] keys = new Object[rows.length][];
      for (int i = 0; i < rows.length; i++) {
        keys[i] = new Object[keyCount];
        java.util.Arrays.fill(keys[i], rows[i][0]);
      }
      fixture.publish(0, keys, 0);
      fixture.table.finalizeState();
      return fixture.table.variant();
    }
  }

  @Test
  void bothVariantsAnswerEveryLookupIdentically() {
    List<List<Long>> answers = new ArrayList<>();
    for (boolean direct : new boolean[] {true, false}) {
      try (HashTableFixture fixture = fixture(options(4, 10, direct), PhysicalTypeId.INTERNAL_ID)) {
        fixture.publish(0, ids(6, 40, 3000, 2), 0);
        fixture.publish(3, ids(6, 41, 10, 2), 3000);
        fixture.table.finalizeState();
        assertEquals(
            direct ? HashTable.Variant.DIRECT : HashTable.Variant.CHAINED, fixture.table.variant());
        List<Long> answer = new ArrayList<>();
        for (long tableId = 5; tableId <= 7; tableId++) {
          for (long offset = 0; offset < 6100; offset++) {
            answer.addAll(fixture.lookup((Object) id(tableId, offset)));
          }
        }
        answers.add(answer);
      }
    }
    assertEquals(3010, answers.getFirst().size());
    assertEquals(answers.get(0), answers.get(1));
    assertNotEquals(List.of(), answers.getFirst());
  }

  /**
   * The table stores the shared key hash itself: a chained entry's hash is the {@link
   * HashDefinitions} of its key, pinned by the function-module hash tests.
   */
  @Test
  void storedHashesAreTheSharedHashDefinitions() {
    try (HashTableFixture fixture =
        fixture(options(4, 14, false), PhysicalTypeId.INTERNAL_ID, PhysicalTypeId.INTERNAL_ID)) {
      fixture.publish(0, new Object[][] {{id(3, 7), id(4, 9)}}, 0);
      fixture.table.finalizeState();
      long entry = fixture.entries(id(3, 7), id(4, 9)).getFirst();
      assertEquals(
          HashDefinitions.combine(
              HashDefinitions.hashInternalId(3, 7), HashDefinitions.hashInternalId(4, 9)),
          fixture.table.hash(entry));
      assertEquals(
          HashDefinitions.hashInteger(7) ^ HashDefinitions.hashInteger(3),
          HashDefinitions.hashInternalId(3, 7),
          "mm(o)^mm(t)");
    }
  }
}
