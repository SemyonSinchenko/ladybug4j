package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.AggregateMerge;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Nested LIST, ARRAY, STRUCT, structural MAP and dense UNION keys through the real hash table:
 * append under every parent selection form and both null policies, finalize, forced collisions,
 * probe, insert-or-find (probe/probe and stored/probe equality), unique-key finalize and the
 * aggregate merge (stored/stored equality), partition release, memory denial, and steady-state
 * allocation.
 */
class HashTableNestedKeyTest {

  private static final long FORCED = 0x0123_4567_89AB_CDEFL;

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());

  private static ExecutionOptions options() {
    return ExecutionOptions.withThreads(4).withHashPartitionBits(4).withJoinChunkShift(14);
  }

  /** Three copies of every distinct value, interleaved, and two null keys. */
  private static Object[][] rows(LogicalType type) {
    List<Object> values = NestedKeyTypes.distinctValues(type);
    List<Object[]> rows = new ArrayList<>();
    for (int copy = 0; copy < 3; copy++) {
      for (Object value : values) {
        rows.add(new Object[] {value});
      }
      if (copy < 2) {
        rows.add(new Object[] {null});
      }
    }
    return rows.toArray(Object[][]::new);
  }

  private static int[] selected(SelectionForm form, int count) {
    List<Integer> positions = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      boolean keep =
          switch (form) {
            case ALL -> true;
            case INDEXED -> i % 2 == 0;
            case BITMASK -> i % 3 != 1;
          };
      if (keep) {
        positions.add(i);
      }
    }
    return positions.stream().mapToInt(Integer::intValue).toArray();
  }

  private SelectionVector selection(
      SelectionForm form, int[] positions, int count, MemoryScope scope) {
    return switch (form) {
      case ALL -> SelectionVector.all(0, count);
      case INDEXED -> SelectionVector.indexed(positions, count, governor, scope);
      case BITMASK -> {
        long[] words = new long[(count + 63) / 64];
        for (int position : positions) {
          words[position >>> 6] |= 1L << position;
        }
        yield SelectionVector.bitmask(words, positions.length, count, governor, scope);
      }
    };
  }

  @Test
  @Timeout(300)
  void everyDuplicateMatchesOnceUnderEverySelectionNullPolicyAndCollision() {
    for (LogicalType type : NestedKeyTypes.ALL) {
      for (KeyEquality equality : KeyEquality.values()) {
        for (SelectionForm form : SelectionForm.values()) {
          for (boolean collide : new boolean[] {false, true}) {
            checkAppendAndProbe(type, equality, form, collide);
          }
        }
      }
    }
  }

  private void checkAppendAndProbe(
      LogicalType type, KeyEquality equality, SelectionForm form, boolean collide) {
    String what = type + " " + equality + " " + form + (collide ? " colliding" : "");
    Object[][] rows = rows(type);
    try (HashTableFixture fixture =
        HashTableFixture.nested(governor, options(), List.of(type), equality, false)) {
      VectorView[] keys = fixture.load(rows, 0, rows.length);
      int[] tuples = selected(form, rows.length);
      // Hashing the selection alone agrees with hashing every row.
      long[] allHashes = new long[rows.length];
      for (int i = 0; i < rows.length; i++) {
        allHashes[i] = fixture.hashes.view().getLong(i);
      }
      VectorView hashView = fixture.hashes.openWriteView(0, rows.length);
      for (int i = 0; i < rows.length; i++) {
        hashView.setLong(i, 0);
      }
      try (SelectionVector selection = selection(form, tuples, rows.length, fixture.scope)) {
        VectorHashFunctions.computeHash(
            fixture.table.keyShape(0),
            fixture.nested[0],
            fixture.keyVectors[0],
            selection,
            hashView);
      }
      for (int i = 0; i < rows.length; i++) {
        boolean chosen = java.util.Arrays.binarySearch(tuples, i) >= 0;
        assertEquals(chosen ? allHashes[i] : 0, hashView.getLong(i), what + " hash of row " + i);
        if (collide) {
          hashView.setLong(i, FORCED);
        }
      }
      VectorView ids = fixture.ids.openWriteView(0, rows.length);
      for (int i = 0; i < rows.length; i++) {
        ids.setLong(i, i);
      }
      HashTable.WorkerPartitions partitions =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      int stored =
          partitions.append(
              keys,
              new int[] {-1},
              fixture.hashes.view(),
              new VectorView[] {fixture.ids.view()},
              new int[] {-1},
              tuples,
              tuples.length,
              new VectorView[0][],
              new int[0][],
              new int[0],
              1);
      fixture.table.publish(0, partitions);
      long copiedBefore = governor.metrics().snapshot().totalCopiedBytes();
      fixture.table.finalizeState();
      assertEquals(
          copiedBefore,
          governor.metrics().snapshot().totalCopiedBytes(),
          what + ": the chunk merge copies no data");
      int expectedStored = 0;
      for (int tuple : tuples) {
        expectedStored += rows[tuple][0] == null && equality == KeyEquality.JOIN ? 0 : 1;
      }
      assertEquals(expectedStored, stored, what);
      assertEquals(expectedStored, fixture.table.rows(), what);
      if (collide) {
        fixture.forcedHash = FORCED;
      }
      List<Object> probes = new ArrayList<>(NestedKeyTypes.distinctValues(type));
      probes.add(null);
      for (Object probe : probes) {
        List<Long> expected = new ArrayList<>();
        if (probe != null || equality == KeyEquality.GROUPING) {
          for (int tuple : tuples) {
            if (java.util.Objects.equals(
                NestedKeyTypes.normalized(rows[tuple][0]), NestedKeyTypes.normalized(probe))) {
              expected.add((long) tuple);
            }
          }
        }
        assertEquals(expected, fixture.lookup(probe), what + " probe " + probe);
      }
    }
  }

  /**
   * Equal physical layouts with different parameterized types never compare: a LIST(DATE) build
   * against a LIST(INT32) probe, and a STRUCT(DOUBLE) build against a STRUCT(INT64) probe, are
   * rejected at the probe-schema check before any comparison, and a comparison with the wrong
   * operand schema fails instead of matching equal raw bytes.
   */
  @Test
  void aProbeOfAnotherSchemaWithTheSamePhysicalLayoutIsRejected() {
    LogicalType date = LogicalType.of(LogicalTypeId.DATE);
    LogicalType int32 = LogicalType.of(LogicalTypeId.INT32);
    LogicalType float64 = LogicalType.of(LogicalTypeId.DOUBLE);
    checkSchemaMismatch(LogicalType.list(date), LogicalType.list(int32), list(7), list(7));
    checkSchemaMismatch(
        LogicalType.struct(List.of(new LogicalType.StructField("a", float64))),
        LogicalType.struct(List.of(new LogicalType.StructField("a", LogicalType.INT64))),
        NestedTestValues.struct(Double.longBitsToDouble(7L)),
        NestedTestValues.struct(7L));
  }

  private void checkSchemaMismatch(
      LogicalType build, LogicalType probe, Object buildValue, Object probeValue) {
    assertEquals(
        NestedVectors.layoutOf(build), NestedVectors.layoutOf(probe), "same physical layout");
    try (HashTableFixture fixture =
        HashTableFixture.nested(governor, options(), List.of(build), KeyEquality.JOIN, false)) {
      fixture.forcedHash = FORCED;
      fixture.publish(0, new Object[][] {{buildValue}}, 0);
      fixture.table.finalizeState();
      QueryExecutionException failure =
          assertThrows(
              QueryExecutionException.class, () -> fixture.table.requireProbeKeys(List.of(probe)));
      assertEquals("LBJ-processor-hash-table", failure.diagnosticId());
      assertTrue(failure.getMessage().contains(probe.toString()), failure.getMessage());
      fixture.table.requireProbeKeys(List.of(build));
      long entry = (long) fixture.table.partitionOf(FORCED) << HashTable.REFERENCE_BITS;
      DataChunkState state = DataChunkState.create(1, governor, fixture.scope);
      ValueVector probeVector =
          NestedTestValues.vector(probe, List.of(probeValue), state, governor, fixture.scope);
      try {
        KeyShape probeShape = KeyShape.of(probe);
        assertThrows(
            IllegalArgumentException.class,
            () ->
                fixture.table.keyEquals(
                    0, entry, probeShape, probeVector.view(), 0, fixture.nested));
        // The same bytes under the build schema are equal: only the schema differs.
        assertTrue(
            fixture.table.keyEquals(
                0, entry, fixture.table.keyShape(0), probeVector.view(), 0, fixture.nested));
      } finally {
        probeVector.close();
        state.close();
      }
    }
  }

  /**
   * A null union and a valid union whose active member value is null are two different keys, and
   * two valid unions with null members are one. Native {@code v0.22.1} tells them apart through the
   * union's parent validity.
   */
  @Test
  void nullUnionAndValidUnionWithNullMemberAreDifferentKeys() {
    LogicalType type = NestedKeyTypes.UNION_INT64_INT64;
    Object[][] rows = {
      {null},
      {NestedTestValues.union(0, null)},
      {NestedTestValues.union(0, null)},
      {null},
      {NestedTestValues.union(0, 5L)}
    };
    try (HashTableFixture fixture =
        HashTableFixture.nested(governor, options(), List.of(type), KeyEquality.GROUPING, false)) {
      fixture.publish(0, rows, 0);
      fixture.table.finalizeState();
      assertEquals(5, fixture.table.rows(), "every row is stored under EQUAL null keys");
      assertEquals(List.of(0L, 3L), fixture.lookup((Object) null), "null unions group");
      assertEquals(
          List.of(1L, 2L),
          fixture.lookup(NestedTestValues.union(0, null)),
          "valid unions with a null member group");
      assertEquals(List.of(4L), fixture.lookup(NestedTestValues.union(0, 5L)));
    }
  }

  @Test
  @Timeout(300)
  void insertOrFindSharesOneEntryPerKeyAcrossBatches() {
    for (LogicalType type : NestedKeyTypes.ALL) {
      for (boolean collide : new boolean[] {false, true}) {
        Object[][] rows = rows(type);
        try (HashTableFixture fixture =
            HashTableFixture.nested(
                governor, options(), List.of(type), KeyEquality.GROUPING, false)) {
          if (collide) {
            fixture.forcedHash = FORCED;
          }
          HashTable.WorkerPartitions partitions =
              fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
          partitions.openDirectory(1024);
          long[] first = fixture.findOrAppend(partitions, rows, 0);
          long[] second = fixture.findOrAppend(partitions, rows, 100);
          Map<Object, Long> byKey = new HashMap<>();
          for (int i = 0; i < rows.length; i++) {
            Object key = NestedKeyTypes.normalized(rows[i][0]);
            Long previous = byKey.putIfAbsent(key, first[i]);
            if (previous != null) {
              assertEquals(previous, first[i], type + " row " + i);
            }
            assertEquals(first[i], second[i], type + " row " + i + " found again");
          }
          for (int i = 0; i < rows.length; i++) {
            for (int j = 0; j < rows.length; j++) {
              boolean equal =
                  java.util.Objects.equals(
                      NestedKeyTypes.normalized(rows[i][0]), NestedKeyTypes.normalized(rows[j][0]));
              assertEquals(equal, first[i] == first[j], type + " rows " + i + ", " + j);
            }
          }
          assertEquals(byKey.size(), partitions.appendedEntries(), type.toString());
          partitions.closeDirectory();
          partitions.close();
        }
      }
    }
  }

  @Test
  @Timeout(300)
  void storedEntriesCompareThroughUniqueFinalizeAndTheAggregateMerge() {
    for (LogicalType type : NestedKeyTypes.ALL) {
      Object[][] distinct =
          NestedKeyTypes.distinctValues(type).stream()
              .map(value -> new Object[] {value})
              .toArray(Object[][]::new);
      try (HashTableFixture fixture =
          HashTableFixture.nested(governor, options(), List.of(type), KeyEquality.JOIN, true)) {
        fixture.forcedHash = FORCED;
        fixture.publish(0, distinct, 0);
        fixture.table.finalizeState();
        assertEquals(distinct.length, fixture.table.rows(), type.toString());
      }
      try (HashTableFixture fixture =
          HashTableFixture.nested(governor, options(), List.of(type), KeyEquality.JOIN, true)) {
        fixture.forcedHash = FORCED;
        fixture.publish(0, distinct, 0);
        fixture.publish(1, new Object[][] {distinct[distinct.length - 1]}, 100);
        QueryExecutionException failure =
            assertThrows(QueryExecutionException.class, fixture.table::finalizeState);
        assertEquals(QueryExecutionException.JOIN_DUPLICATE_KEY, failure.diagnosticId());
      }
      // Two workers insert the same keys; the merge finds one representative per key.
      Object[][] rows = rows(type);
      try (HashTableFixture fixture =
          HashTableFixture.nested(
              governor, options(), List.of(type), KeyEquality.GROUPING, false)) {
        fixture.forcedHash = FORCED;
        for (int worker = 0; worker < 2; worker++) {
          HashTable.WorkerPartitions partitions =
              fixture.table.openPartitions(governor, worker, 0, TestPlans.capacity());
          partitions.openDirectory(1024);
          fixture.findOrAppend(partitions, rows, 0);
          partitions.closeDirectory();
          fixture.table.publish(worker, partitions);
        }
        fixture.table.finalizeRuns();
        int p = fixture.table.partitionOf(FORCED);
        long entries = fixture.table.partitionRows(p);
        long representatives = 0;
        NestedValues[] nested = fixture.table.newNestedKeys(governor);
        try (AggregateMerge merge =
            new AggregateMerge(entries, false, nested, governor, fixture.scope)) {
          long partitionBits = (long) p << HashTable.REFERENCE_BITS;
          for (int c = 0; c < fixture.table.chunkCount(p); c++) {
            for (long local = 0; local < fixture.table.chunkRows(p, c); local++) {
              long entry = partitionBits | ((long) c << fixture.table.chunkShift) | local;
              if (merge.findOrInsert(fixture.table, entry) == HashTable.NO_ENTRY) {
                representatives++;
              }
            }
          }
        }
        HashTable.closeNestedKeys(nested, null);
        // Every distinct value plus the null key, once.
        assertEquals(NestedKeyTypes.distinctValues(type).size() + 1, representatives, type + "");
        assertEquals(2 * representatives, entries, type.toString());
      }
    }
  }

  @Test
  void releasingAPartitionReturnsItsChunkAndNestedStoreBytes() {
    LogicalType type = NestedKeyTypes.LIST_OF_STRUCT;
    try (HashTableFixture fixture =
        HashTableFixture.nested(governor, options(), List.of(type), KeyEquality.JOIN, false)) {
      Object[][] rows = new Object[3000][];
      for (int i = 0; i < rows.length; i++) {
        rows[i] =
            new Object[] {
              list(
                  NestedTestValues.struct(i % 2 == 0, list((long) i, (long) -i)),
                  NestedTestValues.struct(null, list()))
            };
      }
      fixture.publish(0, rows, 0);
      fixture.table.finalizeState();
      long total = fixture.table.bytes();
      int released = 0;
      for (int p = 0; p < fixture.table.partitionCount(); p++) {
        if (fixture.table.chunkCount(p) == 0) {
          continue;
        }
        long chunkOwners = 0;
        for (int c = 0; c < fixture.table.chunkCount(p); c++) {
          chunkOwners += fixture.table.chunkKeys(p, c).allocatedBytes();
        }
        assertTrue(chunkOwners > 0, "nested key stores own their bytes beside the chunk");
        long partitionBytes = fixture.table.partitionBytes(p);
        long outstanding = governor.outstandingBytes();
        fixture.table.releasePartition(p);
        assertEquals(outstanding - partitionBytes, governor.outstandingBytes(), "partition " + p);
        assertEquals(0, fixture.table.partitionBytes(p));
        released++;
        if (released == 2) {
          break;
        }
      }
      assertTrue(fixture.table.bytes() < total);
      // The other partitions stay readable.
      for (int i = 0; i < rows.length; i += 97) {
        int p = fixture.table.partitionOf(fixture.hashOf(rows[i]));
        if (fixture.table.partitionBytes(p) > 0) {
          assertEquals(List.of((long) i), fixture.lookup(rows[i]), "row " + i);
        }
      }
    }
  }

  @Test
  void deniedNestedStoreGrowthFailsAndEveryByteReturns() {
    MemoryGovernor small = new MemoryGovernor(6L << 20, new MemoryMetrics());
    LogicalType type = NestedKeyTypes.LIST_INT64;
    try (HashTableFixture fixture =
        HashTableFixture.nested(small, options(), List.of(type), KeyEquality.JOIN, false)) {
      Object[][] rows = new Object[16][];
      HashTable.WorkerPartitions partitions =
          fixture.table.openPartitions(small, 0, 0, TestPlans.capacity());
      MemoryLimitExceededException denied = null;
      for (int batch = 0; batch < 10_000 && denied == null; batch++) {
        for (int i = 0; i < rows.length; i++) {
          Object[] elements = new Object[200];
          for (int e = 0; e < elements.length; e++) {
            elements[e] = (long) (batch * 31 + i * 7 + e);
          }
          rows[i] = new Object[] {list(elements)};
        }
        try {
          fixture.appendTo(partitions, rows, (long) batch * rows.length);
        } catch (MemoryLimitExceededException failure) {
          denied = failure;
        }
      }
      assertNotEquals(null, denied, "the nested store growth is denied");
      // An abandoned build (failure or cancellation) closes its unpublished partitions.
      partitions.close();
    }
  }

  @Tag("allocation")
  @Test
  void warmedNestedKeyBatchesAllocateOnlyBoundedShells() {
    for (LogicalType type : NestedKeyTypes.ALL) {
      try (HashTableFixture fixture =
          HashTableFixture.nested(
              governor, options(), List.of(type), KeyEquality.GROUPING, false)) {
        Object[][] rows = rows(type);
        VectorView[] keys = fixture.load(rows, 0, rows.length);
        HashTable.WorkerPartitions partitions =
            fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
        partitions.openDirectory(1024);
        int[] tuples = new int[rows.length];
        for (int i = 0; i < tuples.length; i++) {
          tuples[i] = i;
        }
        long[] handles = new long[rows.length];
        VectorView hashes = fixture.hashes.view();
        VectorView[] payloads = {fixture.ids.view()};
        int[] keyFlat = {-1};
        int[] payloadFlat = {-1};
        Runnable find =
            () ->
                partitions.findOrAppend(
                    keys, keyFlat, hashes, payloads, payloadFlat, tuples, rows.length, handles);
        find.run();
        long owners = governor.metrics().snapshot().ownersAllocated();
        AllocationBudget.assertAtMost(type + " insert-or-find hits", 64, find);
        assertEquals(
            owners, governor.metrics().snapshot().ownersAllocated(), type + ": no native growth");
        SelectionVector all = SelectionVector.all(0, rows.length);
        ValueVector key = fixture.keyVectors[0];
        VectorView hashOut = fixture.hashes.openWriteView(0, rows.length);
        Runnable hash =
            () ->
                VectorHashFunctions.computeHash(
                    fixture.table.keyShape(0), fixture.nested[0], key, all, hashOut);
        // The key's validated view shell is the only per-batch allocation: constant per schema
        // node.
        AllocationBudget.assertAtMost(
            type + " nested key hash", OperatorLocalState.BATCH_SHELL_BUDGET_BYTES, hash);
        partitions.closeDirectory();
        partitions.close();
      }
    }
  }
}
