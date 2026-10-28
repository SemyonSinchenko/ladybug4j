package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * The join table on its own (tasks 2.1-2.3): off-heap chunks per worker partition combined without
 * copying, governor accounting and release on every path, the chained directory with its tag filter
 * and LIFO chains, the int32 row limit, the direct-address variant with its finalize-time choice
 * and duplicate fallback, and a heap object count that does not grow with the build.
 */
class JoinHashTableTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());

  /** One open table under its own query scope and a started context. */
  private final class Fixture implements AutoCloseable {
    final MemoryScope scope = MemoryScope.create("join-table-test", ScopeRole.QUERY);
    final ExecutionContext context;
    final JoinHashTable table;
    final DataChunk keys;
    final ValueVector[] keyVectors;
    final ValueVector hashes;
    final long baseline = governor.outstandingBytes();

    Fixture(ExecutionOptions options, int keyCount, long rowLimit) {
      this(options, keyCount, rowLimit, false);
    }

    Fixture(ExecutionOptions options, int keyCount, long rowLimit, boolean uniqueKeys) {
      context = TestPlans.context(governor, scope, options);
      context.start(
          TestPlans.plan(
              TestPlans.descriptor(1),
              TestPlans.NumberSource.of(0, 1, 1, SelectionForm.ALL),
              new TestPlans.CountingSink(
                  1,
                  TestPlans.NumberSource.of(0, 1, 1, SelectionForm.ALL),
                  new int[] {0},
                  false,
                  null)));
      table = new JoinHashTable(1, context, keyCount, List.of(), List.of(), uniqueKeys, rowLimit);
      keys = DataChunk.create(TestPlans.capacity(), governor, scope);
      keyVectors = new ValueVector[keyCount];
      for (int k = 0; k < keyCount; k++) {
        keyVectors[k] =
            ValueVector.allocate(JoinTestPlans.ID, keys.capacity(), keys.state(), governor, scope);
        keys.setVector(k, keyVectors[k]);
      }
      hashes =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, false), keys.capacity(), keys.state(), governor, scope);
      keys.setVector(keyCount, hashes);
    }

    /** Appends {@code ids[k][row]} key tuples as one worker's partition and publishes it. */
    JoinHashTable.Partition append(int worker, long[][][] ids) {
      JoinHashTable.Partition partition =
          table.openPartition(governor, worker, 0, TestPlans.capacity());
      int rows = ids[0].length;
      int[] tuples = new int[TestPlans.capacity()];
      for (int start = 0; start < rows; start += TestPlans.capacity()) {
        int count = Math.min(TestPlans.capacity(), rows - start);
        keys.reset(count);
        VectorView[] views = new VectorView[keyVectors.length];
        int[] flat = new int[keyVectors.length];
        for (int k = 0; k < keyVectors.length; k++) {
          VectorView view = keyVectors[k].openWriteView(0, count);
          for (int i = 0; i < count; i++) {
            view.setId(i, ids[k][start + i][0], ids[k][start + i][1]);
          }
          views[k] = keyVectors[k].view();
          flat[k] = -1;
        }
        for (int i = 0; i < count; i++) {
          tuples[i] = i;
        }
        hashes.setBaseAndCount(0, count);
        VectorView hashView = hashes.view();
        for (int k = 0; k < keyVectors.length; k++) {
          if (k == 0) {
            VectorHashFunctions.computeHash(
                PhysicalTypeId.INTERNAL_ID, keyVectors[k], keys.state().selection(), hashView);
          } else {
            VectorHashFunctions.combineHash(
                PhysicalTypeId.INTERNAL_ID, keyVectors[k], keys.state().selection(), hashView);
          }
        }
        partition.append(
            views,
            flat,
            hashView,
            new VectorView[0],
            new int[0],
            tuples,
            count,
            new long[0],
            new int[0]);
      }
      return partition;
    }

    /** Every row whose keys equal {@code key}, by the table's own lookup. */
    List<Integer> lookup(long[]... key) {
      List<Integer> rows = new ArrayList<>();
      switch (table.variant) {
        case EMPTY -> {}
        case DIRECT -> {
          int row = table.directRow(key[0][0], key[0][1]);
          if (row >= 0) {
            rows.add(row);
          }
        }
        case CHAINED -> {
          long hash = JoinHashTable.idHash(key[0][0], key[0][1]);
          for (int k = 1; k < key.length; k++) {
            hash = JoinHashTable.combine(hash, JoinHashTable.idHash(key[k][0], key[k][1]));
          }
          for (int row = table.head(hash); row >= 0; row = table.next(row)) {
            boolean equal = table.hash(row) == hash;
            for (int k = 0; k < key.length && equal; k++) {
              equal = table.keyTableId(k, row) == key[k][0] && table.keyOffset(k, row) == key[k][1];
            }
            if (equal) {
              rows.add(row);
            }
          }
        }
      }
      return rows;
    }

    @Override
    public void close() {
      table.close();
      keys.close();
      scope.close();
      assertEquals(baseline, governor.outstandingBytes(), "every native byte was released");
    }
  }

  private static ExecutionOptions options(int chunkShift, boolean direct) {
    return ExecutionOptions.withThreads(4).withJoinChunkShift(chunkShift).withDirectJoin(direct);
  }

  private static long[][] ids(long tableId, long from, int count, long step) {
    long[][] rows = new long[count][];
    for (int i = 0; i < count; i++) {
      rows[i] = new long[] {tableId, from + i * step};
    }
    return rows;
  }

  @Test
  void rowsOfSeveralWorkersKeepTheirGlobalRowIdsAfterCombine() {
    long owners = governor.metrics().snapshot().ownersAllocated();
    try (Fixture fixture = new Fixture(options(4, false), 1, JoinHashTable.MAX_ROWS)) {
      // 16-row chunks: every worker ends in a partly filled chunk, so row IDs are sparse.
      fixture.table.publish(0, fixture.append(0, new long[][][] {ids(5, 0, 37, 1)}));
      fixture.table.publish(2, fixture.append(2, new long[][][] {ids(5, 1000, 21, 1)}));
      fixture.table.publish(1, fixture.append(1, new long[][][] {ids(5, 500, 16, 1)}));
      assertTrue(governor.outstandingBytes() > fixture.baseline, "chunks are governor-accounted");
      fixture.table.finalizeState();
      assertEquals(JoinHashTable.Variant.CHAINED, fixture.table.variant);
      assertEquals(74, fixture.table.rows);
      TreeSet<Integer> seen = new TreeSet<>();
      for (long[][] range :
          new long[][][] {ids(5, 0, 37, 1), ids(5, 500, 16, 1), ids(5, 1000, 21, 1)}) {
        for (long[] key : range) {
          List<Integer> rows = fixture.lookup(key);
          assertEquals(1, rows.size(), "key " + key[1]);
          int row = rows.getFirst();
          assertEquals(key[1], fixture.table.keyOffset(0, row));
          assertTrue(seen.add(row));
        }
      }
      // Worker 0's chunks come first, then worker 1's, then worker 2's: chunk = row >>> 4.
      assertEquals(0, fixture.lookup(new long[] {5, 0}).getFirst() >>> 4);
      assertEquals(3, fixture.lookup(new long[] {5, 500}).getFirst() >>> 4);
      assertEquals(4, fixture.lookup(new long[] {5, 1000}).getFirst() >>> 4);
    }
    MemoryMetrics.Snapshot metrics = governor.metrics().snapshot();
    assertTrue(metrics.ownersAllocated() > owners);
    assertEquals(metrics.ownersAllocated(), metrics.ownersReleased(), "released exactly once");
    assertEquals(metrics.leasesRetained(), metrics.leasesReleased(), "leases released once");
  }

  @Test
  void aGovernorDenialDuringAppendFailsWithoutLeaking() {
    MemoryGovernor small = new MemoryGovernor(64 * 1024, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("denial", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(small, scope, options(14, true));
    DataChunk keys = DataChunk.create(TestPlans.capacity(), governor, scope);
    ValueVector vector =
        ValueVector.allocate(JoinTestPlans.ID, keys.capacity(), keys.state(), governor, scope);
    keys.setVector(0, vector);
    ValueVector hashes =
        ValueVector.allocate(
            VectorLayout.fixedWidth(8, false), keys.capacity(), keys.state(), governor, scope);
    keys.setVector(1, hashes);
    keys.reset(1);
    vector.openWriteView(0, 1).setId(0, 1, 1);
    hashes.openWriteView(0, 1).setLong(0, JoinHashTable.idHash(1, 1));
    JoinHashTable table = new JoinHashTable(0, context, 1, List.of(), List.of(), false, 10);
    JoinHashTable.Partition partition = table.openPartition(small, 0, 0, 1);
    assertThrows(
        MemoryLimitExceededException.class,
        () ->
            partition.append(
                new VectorView[] {vector.view()},
                new int[] {-1},
                hashes.view(),
                new VectorView[0],
                new int[0],
                new int[] {0},
                1,
                new long[0],
                new int[0]));
    partition.close();
    table.close();
    keys.close();
    scope.close();
    assertEquals(0, small.outstandingBytes());
  }

  @Test
  void theJoinTableHeapDoesNotGrowWithTheBuild() {
    // 2^17-row chunks: both builds fit one chunk, so the object count is equal.
    assertEquals(
        joinTableObjects(17, 1_000),
        joinTableObjects(17, 100_000),
        "live heap objects of a one-chunk join table");
    // The default 2^14-row chunks: 1, 4, and 7 chunks. Objects grow by one per-chunk constant.
    long oneChunk = joinTableObjects(14, 1_000);
    long fourChunks = joinTableObjects(14, 4 << 14);
    long sevenChunks = joinTableObjects(14, 100_000);
    long perChunk = (fourChunks - oneChunk) / 3;
    assertTrue(perChunk > 0 && perChunk <= 8, "objects per chunk: " + perChunk);
    assertEquals(3 * perChunk, fourChunks - oneChunk, "linear in chunks");
    assertEquals(6 * perChunk, sevenChunks - oneChunk, "linear in chunks, not in rows");
  }

  private long joinTableObjects(int chunkShift, int rows) {
    try (Fixture fixture = new Fixture(options(chunkShift, true), 1, JoinHashTable.MAX_ROWS)) {
      fixture.table.publish(0, fixture.append(0, new long[][][] {ids(3, 0, rows, 1)}));
      fixture.table.finalizeState();
      assertEquals(JoinHashTable.Variant.DIRECT, fixture.table.variant);
      return reachableObjects(fixture.table);
    }
  }

  /**
   * Counts the objects reachable from {@code root} through processor-package objects and arrays;
   * foreign objects (segments, owners, leases, governor, context) are counted once, not traversed.
   */
  private static long reachableObjects(Object root) {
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
      if (!type.getPackageName().equals(JoinHashTable.class.getPackageName())) {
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
  void anEmptyBuildFinalizesIntoTheEmptyVariant() {
    try (Fixture fixture = new Fixture(options(14, true), 1, JoinHashTable.MAX_ROWS)) {
      fixture.table.publish(0, fixture.append(0, new long[][][] {new long[0][]}));
      fixture.table.finalizeState();
      assertEquals(JoinHashTable.Variant.EMPTY, fixture.table.variant);
      assertEquals(List.of(), fixture.lookup(new long[] {1, 1}));
    }
  }

  @Test
  void anAllDuplicateBuildChainsEveryRowLastInFirstOut() {
    try (Fixture fixture = new Fixture(options(6, true), 1, JoinHashTable.MAX_ROWS)) {
      fixture.table.publish(0, fixture.append(0, new long[][][] {ids(2, 7, 200, 0)}));
      fixture.table.finalizeState();
      assertEquals(JoinHashTable.Variant.CHAINED, fixture.table.variant, "the duplicate fallback");
      List<Integer> rows = fixture.lookup(new long[] {2, 7});
      assertEquals(200, rows.size());
      List<Integer> descending = new ArrayList<>(rows);
      descending.sort((a, b) -> Integer.compare(b, a));
      assertEquals(descending, rows, "native insertEntry pushes onto the chain head");
    }
  }

  @Test
  void multiKeyTuplesMatchOnlyOnEveryKey() {
    try (Fixture fixture = new Fixture(options(8, true), 2, JoinHashTable.MAX_ROWS)) {
      long[][] first = new long[400][];
      long[][] second = new long[400][];
      for (int i = 0; i < 400; i++) {
        first[i] = new long[] {1, i % 20};
        second[i] = new long[] {2, i / 20};
      }
      fixture.table.publish(0, fixture.append(0, new long[][][] {first, second}));
      fixture.table.finalizeState();
      assertEquals(JoinHashTable.Variant.CHAINED, fixture.table.variant, "several keys chain");
      for (int a = 0; a < 20; a++) {
        for (int b = 0; b < 20; b++) {
          assertEquals(1, fixture.lookup(new long[] {1, a}, new long[] {2, b}).size());
        }
        assertEquals(0, fixture.lookup(new long[] {1, a}, new long[] {2, 20 + a}).size());
        assertEquals(0, fixture.lookup(new long[] {2, a}, new long[] {1, a}).size());
      }
    }
  }

  @Test
  void theTagFilterRejectsOccupiedSlotsWithoutTouchingRows() {
    try (Fixture fixture = new Fixture(options(14, false), 1, JoinHashTable.MAX_ROWS)) {
      fixture.table.publish(0, fixture.append(0, new long[][][] {ids(4, 0, 1000, 1)}));
      fixture.table.finalizeState();
      int rejected = 0;
      for (long offset = 10_000; offset < 12_000; offset++) {
        long hash = JoinHashTable.idHash(4, offset);
        if (fixture.table.slotWord(hash) != 0 && fixture.table.head(hash) < 0) {
          rejected++;
        }
        assertEquals(List.of(), fixture.lookup(new long[] {4, offset}));
      }
      assertTrue(rejected > 100, "occupied slots rejected by the tag filter: " + rejected);
    }
  }

  @Test
  void equalOffsetsInDifferentTablesStayDistinct() {
    try (Fixture fixture = new Fixture(options(14, true), 1, JoinHashTable.MAX_ROWS)) {
      long[][] rows = new long[200][];
      for (int i = 0; i < 200; i++) {
        rows[i] = new long[] {1 + i % 2, i / 2};
      }
      fixture.table.publish(0, fixture.append(0, new long[][][] {rows}));
      fixture.table.finalizeState();
      assertEquals(JoinHashTable.Variant.CHAINED, fixture.table.variant, "a second table chains");
      for (int offset = 0; offset < 100; offset++) {
        for (long tableId : new long[] {1, 2}) {
          List<Integer> found = fixture.lookup(new long[] {tableId, offset});
          assertEquals(1, found.size());
          assertEquals(tableId, fixture.table.keyTableId(0, found.getFirst()));
        }
        assertEquals(List.of(), fixture.lookup(new long[] {3, offset}));
      }
    }
  }

  @Test
  void theRowLimitFailsBeforeTheDirectoryAndCleanupReleasesEverything() {
    try (Fixture fixture = new Fixture(options(14, true), 1, 5)) {
      fixture.table.publish(0, fixture.append(0, new long[][][] {ids(1, 0, 10, 1)}));
      QueryExecutionException failure =
          assertThrows(QueryExecutionException.class, fixture.table::finalizeState);
      assertEquals(QueryExecutionException.JOIN_ROW_LIMIT, failure.diagnosticId());
      assertTrue(failure.getMessage().contains("10 rows"), failure.getMessage());
      assertTrue(failure.getMessage().contains("limit is 5"), failure.getMessage());
      fixture.table.close();
      JoinTestPlans.assertScopesReleased(fixture.scope);
    }
    MemoryMetrics.Snapshot metrics = governor.metrics().snapshot();
    assertTrue(metrics.ownersAllocated() > 0);
    assertEquals(metrics.ownersAllocated(), metrics.ownersReleased(), "owners released once");
    assertEquals(metrics.leasesRetained(), metrics.leasesReleased(), "leases released once");
    assertEquals(0, metrics.leasesOutstanding());
  }

  @Test
  void finalizeRunsExactlyOnce() {
    try (Fixture fixture = new Fixture(options(14, true), 1, JoinHashTable.MAX_ROWS)) {
      fixture.table.publish(0, fixture.append(0, new long[][][] {ids(1, 0, 10, 1)}));
      fixture.table.finalizeState();
      assertThrows(IllegalStateException.class, fixture.table::finalizeState);
      JoinHashTable.Partition late = fixture.table.openPartition(governor, 0, 0, 1);
      assertThrows(IllegalStateException.class, () -> fixture.table.publish(0, late));
      late.close();
    }
  }

  @Test
  void aDuplicateFailsAJoinThatNeedsUniqueKeys() {
    for (boolean direct : new boolean[] {true, false}) {
      try (Fixture fixture = new Fixture(options(14, direct), 1, JoinHashTable.MAX_ROWS, true)) {
        long[][] rows = ids(1, 0, 50, 1);
        rows[49] = new long[] {1, 17};
        fixture.table.publish(0, fixture.append(0, new long[][][] {rows}));
        QueryExecutionException failure =
            assertThrows(QueryExecutionException.class, fixture.table::finalizeState);
        assertEquals(QueryExecutionException.JOIN_DUPLICATE_KEY, failure.diagnosticId());
      }
    }
  }

  @Test
  void theDirectVariantIsChosenOnlyForUniqueDenseSingleTableSingleKeyBuilds() {
    assertSame(JoinHashTable.Variant.DIRECT, variantOf(true, 1, ids(1, 100, 500, 1)));
    assertSame(JoinHashTable.Variant.DIRECT, variantOf(true, 1, ids(1, 100, 500, 4)));
    assertSame(JoinHashTable.Variant.CHAINED, variantOf(true, 1, ids(1, 100, 500, 5)), "sparse");
    assertSame(JoinHashTable.Variant.CHAINED, variantOf(false, 1, ids(1, 100, 500, 1)), "off");
    long[][] duplicate = ids(1, 100, 500, 1);
    duplicate[499] = new long[] {1, 100};
    assertSame(JoinHashTable.Variant.CHAINED, variantOf(true, 1, duplicate), "first duplicate");
    long[][] tables = ids(1, 100, 500, 1);
    tables[3] = new long[] {2, 103};
    assertSame(JoinHashTable.Variant.CHAINED, variantOf(true, 1, tables), "a second table");
    assertSame(JoinHashTable.Variant.CHAINED, variantOf(true, 2, ids(1, 100, 500, 1)), "two keys");
  }

  private JoinHashTable.Variant variantOf(boolean direct, int keyCount, long[][] rows) {
    try (Fixture fixture = new Fixture(options(14, direct), keyCount, JoinHashTable.MAX_ROWS)) {
      long[][][] keys = new long[keyCount][][];
      for (int k = 0; k < keyCount; k++) {
        keys[k] = rows;
      }
      fixture.table.publish(0, fixture.append(0, keys));
      fixture.table.finalizeState();
      return fixture.table.variant;
    }
  }

  @Test
  void bothVariantsAnswerEveryLookupIdentically() {
    long[][] rows = ids(6, 40, 3000, 2);
    List<List<Long>> answers = new ArrayList<>();
    for (boolean direct : new boolean[] {true, false}) {
      try (Fixture fixture = new Fixture(options(10, direct), 1, JoinHashTable.MAX_ROWS)) {
        fixture.table.publish(0, fixture.append(0, new long[][][] {rows}));
        fixture.table.publish(3, fixture.append(3, new long[][][] {ids(6, 41, 10, 2)}));
        fixture.table.finalizeState();
        assertEquals(
            direct ? JoinHashTable.Variant.DIRECT : JoinHashTable.Variant.CHAINED,
            fixture.table.variant);
        List<Long> answer = new ArrayList<>();
        for (long tableId = 5; tableId <= 7; tableId++) {
          for (long offset = 0; offset < 6100; offset++) {
            for (int row : fixture.lookup(new long[] {tableId, offset})) {
              answer.add(tableId * 100_000 + fixture.table.keyOffset(0, row));
            }
          }
        }
        answers.add(answer);
      }
    }
    assertEquals(3010, answers.getFirst().size());
    assertEquals(answers.get(0), answers.get(1));
  }
}
