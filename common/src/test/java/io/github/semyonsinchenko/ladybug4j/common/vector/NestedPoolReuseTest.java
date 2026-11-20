package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Pooled reuse of nested batches: generation guards reach every child shell, retained descendant
 * authority discards the slot instead of letting a later borrow overwrite it, oversized child
 * stores are not retained, and warmed stable-shape batches allocate no native memory and only the
 * documented per-schema-node shell constant on the heap.
 */
class NestedPoolReuseTest {

  private static final VectorLayout INT64 = VectorLayout.fixedWidth(8, true);
  private static final VectorLayout LIST_OF_STRUCT =
      VectorLayout.list(
          VectorLayout.struct(List.of("k", "v"), List.of(VectorLayout.utf8(true), INT64), true),
          true);
  private static final VectorLayout UNION =
      VectorLayout.denseUnion(
          List.of("i", "a"), List.of(INT64, VectorLayout.fixedList(INT64, 2, true)));
  private static final List<VectorLayout> SHAPE = List.of(LIST_OF_STRUCT, UNION);

  @Test
  void pooledBorrowsReuseChildContainersWithFreshChildShells() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("pool", ScopeRole.WORKER);
        DataChunkPool pool = DataChunkPool.create("nested", 1, 16, governor, scope)) {
      PooledBatch first = pool.acquire(SHAPE);
      ValueVector list = first.chunk().vector(0);
      ValueVector[] listChildren = list.childContainer();
      ValueVector[] structChildren = list.child(0).childContainer();
      ValueVector[] unionChildren = first.chunk().vector(1).childContainer();
      ValueVector savedEntries = list.child(0);
      ValueVector savedValues = list.child(0).child(1);
      first.close();
      for (int round = 0; round < 5; round++) {
        PooledBatch next = pool.acquire();
        ValueVector reusedList = next.chunk().vector(0);
        // No array per acquisition: every nested parent refills its slot's child container.
        assertSame(listChildren, reusedList.childContainer());
        assertSame(structChildren, reusedList.child(0).childContainer());
        assertSame(unionChildren, next.chunk().vector(1).childContainer());
        // The entries are fresh generation-checked shells; saved ones stay stale.
        assertNotSame(savedEntries, reusedList.child(0));
        assertNotSame(savedValues, reusedList.child(0).child(1));
        assertThrows(IllegalStateException.class, savedEntries::count);
        assertThrows(IllegalStateException.class, () -> savedValues.getLong(0));
        reusedList.child(0).child(1).setLong(0, round);
        assertEquals(round, reusedList.child(0).child(1).getLong(0));
        next.close();
      }
      assertEquals(5, governor.metrics().snapshot().poolReuses());
    }
  }

  @Test
  void savedChildViewsFromAReturnedBorrowAreStale() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("pool", ScopeRole.WORKER);
        DataChunkPool pool = DataChunkPool.create("nested", 1, 16, governor, scope)) {
      PooledBatch first = pool.acquire(SHAPE);
      ValueVector savedChild = first.chunk().vector(0).child(0);
      ValueVector savedGrandchild = savedChild.child(1);
      ValueVector savedMember = first.chunk().vector(1).child(1).child(0);
      first.close();
      assertThrows(IllegalStateException.class, savedChild::count);
      assertThrows(IllegalStateException.class, savedGrandchild::view);
      assertThrows(IllegalStateException.class, () -> savedMember.getLong(0));

      PooledBatch second = pool.acquire();
      assertNotSame(savedChild, second.chunk().vector(0).child(0), "fresh child shells");
      assertEquals(0, second.chunk().vector(0).child(0).count(), "child domain reset");
      assertThrows(IllegalStateException.class, savedChild::count);
      second.close();
      assertEquals(1, governor.metrics().snapshot().poolReuses());
    }
  }

  @Test
  void retainedDescendantAuthorityDiscardsItsSlotAndStaysReadable() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("pool", ScopeRole.WORKER);
        DataChunkPool pool = DataChunkPool.create("nested", 1, 16, governor, scope)) {
      PooledBatch batch = pool.acquire(SHAPE);
      ValueVector values = batch.chunk().vector(0).child(0).child(1);
      values.setLong(0, 99);
      // A consumer retains a grandchild buffer without a declared publication.
      MemoryScope consumer = scope.createChild("consumer", ScopeRole.WORKER);
      BufferLease escaped = values.valueBufferForPublication().owner().lease(consumer);
      batch.close();
      assertEquals(1, governor.metrics().snapshot().poolDiscards(), "foreign child authority");

      PooledBatch next = pool.acquire();
      ValueVector reused = next.chunk().vector(0).child(0).child(1);
      reused.setLong(0, -1);
      assertEquals(
          99, escaped.segment().get(NativeLayouts.LE_LONG, 0), "the later borrow writes elsewhere");
      next.close();
      escaped.close();
      consumer.close();
      assertEquals(2, governor.metrics().snapshot().poolAllocations(), "one rebuilt slot");
    }
  }

  @Test
  void childSliceTakenDuringABorrowDiscardsItsSlot() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("pool", ScopeRole.WORKER);
        DataChunkPool pool = DataChunkPool.create("nested", 2, 16, governor, scope)) {
      PooledBatch batch = pool.acquire(SHAPE);
      ValueVector member = batch.chunk().vector(1).child(1);
      ValueVector slice = member.slice(0, 1);
      assertTrue(batch.chunk().vector(1).hasExtraAuthority(), "the slice is descendant authority");
      slice.close();
      assertTrue(!batch.chunk().vector(1).hasExtraAuthority());
      batch.close();
      assertEquals(0, governor.metrics().snapshot().poolDiscards());
    }
  }

  @Test
  void oversizedChildStoresAreNotRetained() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("pool", ScopeRole.WORKER);
        DataChunkPool pool = DataChunkPool.create("nested", 1, 16, governor, scope)) {
      PooledBatch batch = pool.acquire(SHAPE);
      ValueVector list = batch.chunk().vector(0);
      list.ensureChildCapacity(0, 1 << 16);
      batch.close();
      assertEquals(1, governor.metrics().snapshot().poolDiscards(), "child store above ceiling");

      PooledBatch small = pool.acquire();
      assertEquals(16, small.chunk().vector(0).child(0).capacity(), "rebuilt at initial size");
      small.close();
      assertEquals(0, governor.metrics().snapshot().poolDiscards() - 1);
    }
  }

  @Test
  void stressAlternatesLargeSmallEmptyAndNullBatches() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("pool", ScopeRole.WORKER);
        DataChunkPool pool = DataChunkPool.create("nested", 1, 16, governor, scope, 1L << 20)) {
      pool.defineShape(SHAPE);
      for (int round = 0; round < 40; round++) {
        PooledBatch batch = pool.acquire();
        int rows =
            switch (round % 4) {
              case 0 -> 16;
              case 1 -> 3;
              case 2 -> 0;
              default -> 5;
            };
        boolean nullRows = round % 4 == 3;
        int perRow = round % 4 == 0 ? 2 : 1;
        fill(batch.chunk(), rows, perRow, nullRows, round);
        assertBatch(batch.chunk(), rows, perRow, nullRows, round);
        batch.close();
      }
      MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
      assertEquals(0, snapshot.poolDiscards());
      assertEquals(39, snapshot.poolReuses());
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(120)
  void warmedNestedBatchesStayWithinTheSchemaNodeShellAllowance() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MemoryScope scope = MemoryScope.create("pool", ScopeRole.WORKER);
        DataChunkPool pool = DataChunkPool.create("nested", 1, 2048, governor, scope, 16L << 20)) {
      pool.defineShape(SHAPE);
      Runnable few = () -> cycle(pool, 4, 1);
      Runnable many = () -> cycle(pool, 2048, 3);
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        few.run();
        many.run();
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      long fewBytes = AllocationBudget.bytesPerIteration(few);
      long manyBytes = AllocationBudget.bytesPerIteration(many);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.ownersAllocated(), after.ownersAllocated(), "no native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "no arena activity");
      assertEquals(before.leasesRetained(), after.leasesRetained(), "no lease per batch");
      assertEquals(before.currentBytes(), after.currentBytes());
      AllocationBudget.assertRowCountIndependent("nested pooled batch", fewBytes, manyBytes, 64);
      long budget = DataChunkPool.borrowShellBudgetBytes(SHAPE);
      assertTrue(
          manyBytes <= budget,
          "nested pooled batch allocated " + manyBytes + " heap bytes; shell budget is " + budget);
    }
  }

  /** One borrow: write both columns, read them through views, reset by returning. */
  private static void cycle(DataChunkPool pool, int rows, int perRow) {
    PooledBatch batch = pool.acquire();
    DataChunk chunk = batch.chunk();
    ValueVector list = chunk.vector(0);
    ValueVector union = chunk.vector(1);
    int children = rows * perRow;
    list.ensureChildCapacity(0, children);
    ValueVector values = list.child(0).child(1);
    VectorView valueView = values.openWriteView(0, children);
    for (int i = 0; i < children; i++) {
      valueView.setLong(i, i);
    }
    VectorView offsets = list.openWriteView(0, rows);
    for (int row = 0; row <= rows; row++) {
      offsets.setListOffset(row, row * perRow);
    }
    list.child(0).setBaseAndCount(0, children);
    list.setBaseAndCount(0, rows);
    ValueVector ints = union.child(0);
    VectorView intView = ints.openWriteView(0, rows);
    VectorView unionView = union.openWriteView(0, rows);
    for (int row = 0; row < rows; row++) {
      intView.setLong(row, row);
      unionView.setUnionRow(row, 0, row);
    }
    ints.setBaseAndCount(0, rows);
    union.setBaseAndCount(0, rows);
    chunk.setCount(rows);
    VectorView read = list.view();
    VectorView readUnion = union.view();
    long sum = 0;
    VectorView entryValues = read.child(0).child(1);
    for (int row = 0; row < read.count(); row++) {
      for (int e = read.listStart(row); e < read.listEnd(row); e++) {
        sum += entryValues.getLong(e);
      }
      sum += readUnion.child(readUnion.typeId(row)).getLong(readUnion.unionOffset(row));
    }
    if (sum < 0) {
      throw new AssertionError(sum);
    }
    batch.close();
  }

  private static void fill(DataChunk chunk, int rows, int perRow, boolean nullRows, int round) {
    ValueVector list = chunk.vector(0);
    int children = rows * perRow;
    list.ensureChildCapacity(0, children);
    ValueVector entries = list.child(0);
    for (int i = 0; i < children; i++) {
      entries.child(0).appendUtf8(i, ("k" + round + "-" + i).getBytes(StandardCharsets.UTF_8));
      entries.child(1).setLong(i, round * 100L + i);
    }
    entries.setBaseAndCount(0, children);
    for (int row = 0; row <= rows; row++) {
      list.setListOffset(row, row * perRow);
    }
    ValueVector union = chunk.vector(1);
    ValueVector arrays = union.child(1);
    ValueVector ints = union.child(0);
    for (int row = 0; row < rows; row++) {
      if (nullRows) {
        list.setNull(row);
        arrays.setNull(row);
        ints.setNull(row);
        union.setNullUnionRow(row, row);
      } else {
        arrays.child(0).setLong(2 * row, round);
        arrays.child(0).setLong(2 * row + 1, -round);
        union.setUnionRow(row, (byte) 1, row);
      }
    }
    ints.setBaseAndCount(0, nullRows ? rows : 0);
    arrays.setBaseAndCount(0, rows);
    list.setBaseAndCount(0, rows);
    union.setBaseAndCount(0, rows);
    chunk.setCount(rows);
  }

  private static void assertBatch(
      DataChunk chunk, int rows, int perRow, boolean nullRows, int round) {
    VectorView list = chunk.vector(0).view();
    VectorView union = chunk.vector(1).view();
    assertEquals(rows, list.count());
    assertEquals(rows * perRow, list.child(0).count(), "child count of this batch only");
    assertEquals(
        nullRows ? rows : 0, union.child(0).count(), "member zero holds only null-union rows");
    for (int row = 0; row < rows; row++) {
      assertEquals(!nullRows, list.isValid(row));
      assertEquals(!nullRows, union.isValid(row));
      VectorView values = list.child(0).child(1);
      assertEquals(round * 100L + row * perRow, values.getLong(list.listStart(row)));
      if (!nullRows) {
        VectorView array = union.child(1).child(0);
        assertEquals(round, array.getLong(2 * union.unionOffset(row)));
      }
    }
  }
}
