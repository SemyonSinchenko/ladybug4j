package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The off-heap rebuilt index contract: warm lookups allocate nothing on the heap, and the heap
 * object graph of a rebuilt index does not grow with its entry count.
 *
 * <p>Per-context constant: a read context allocates its scratch and its four-entry pinned-index
 * array when it is created, and grows the pinned array only when one window pins more than four
 * indexes. The warm-up below covers both, so the measured lookups must allocate zero bytes.
 */
class RebuiltIndexAllocationTest {

  private static final String PACKAGE = "io.github.semyonsinchenko.ladybug4j.";

  @Tag("allocation")
  @Test
  void warmRebuiltLookupsAllocateNothing() {
    try (MemoryScope scope = MemoryScope.create("rebuilt-allocation", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED);
          IndexReadContext context = opened.store().newReadContext(governor);
          ValueVector personKey = IndexStoreSmokeTest.longVector(governor, scope, 42);
          ValueVector stringPkKey = IndexStoreSmokeTest.stringVector(governor, scope, "beta");
          ValueVector firstName = IndexStoreSmokeTest.stringVector(governor, scope, "Alice");
          ValueVector lower = IndexStoreSmokeTest.stringVector(governor, scope, "A");
          ValueVector upper = IndexStoreSmokeTest.stringVector(governor, scope, "C")) {
        NodeTable person = opened.table("Person");
        NodeTable stringPk = opened.table("StringPk");
        long[] out = new long[64];
        assertEquals(41, person.lookupPrimaryKey(personKey, 0, context));
        assertEquals(1, stringPk.lookupPrimaryKey(stringPkKey, 0, context));
        assertEquals(
            IndexAccessMode.REBUILT, person.indexDescriptor("personFirstName").plannedMode());

        AllocationBudget.assertAtMost(
            "warm rebuilt INT64 primary lookup",
            0,
            () -> person.lookupPrimaryKey(personKey, 0, context));
        AllocationBudget.assertAtMost(
            "warm rebuilt STRING primary lookup",
            0,
            () -> stringPk.lookupPrimaryKey(stringPkKey, 0, context));
        AllocationBudget.assertAtMost(
            "warm rebuilt STRING ordered equality",
            0,
            () ->
                person.lookupSecondary("personFirstName", firstName, 0, out, out.length, context));
        AllocationBudget.assertAtMost(
            "warm rebuilt STRING ordered range",
            0,
            () ->
                person.scanSecondaryRange(
                    "personFirstName", lower, 0, true, upper, 0, false, out, out.length, context));
        AllocationBudget.assertAtMost(
            "warm rebuilt lookup in a new window per lookup",
            0,
            () -> {
              person.lookupPrimaryKey(personKey, 0, context);
              context.endWindow();
            });
      }
    }
  }

  @Tag("allocation")
  @Test
  void warmRebuiltDatePrimaryLookupAllocatesNothing(@TempDir Path tempDir) {
    long[] days = new long[200];
    for (int i = 0; i < days.length; i++) {
      days[i] = 7_000 + i * 3L;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("date-pk")
            .column(
                "day",
                SyntheticScanTable.DATE_TYPE,
                days,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("rebuilt-date", ScopeRole.QUERY)) {
      OwnedIndex index =
          IndexRebuilder.rebuild(
              TestReads.snapshot(opened.table()),
              primaryInfo(SyntheticScanTable.DATE_TYPE.physicalCode()),
              opened.table(),
              governor,
              scope,
              new IndexMetrics());
      try (IndexReadContext context = new IndexReadContext(governor);
          ValueVector key = IndexStoreSmokeTest.intVector(governor, scope, 7_000 + 3 * 17)) {
        StorageIndex.Visibility visible = StorageIndex.Visibility.all();
        assertEquals(17, index.lookupPrimary(key, 0, visible, context));
        AllocationBudget.assertAtMost(
            "warm rebuilt DATE primary lookup",
            0,
            () -> index.lookupPrimary(key, 0, visible, context));
      } finally {
        index.release();
      }
      assertTrue(index.residency().released());
    } finally {
      opened.file().close();
    }
  }

  /**
   * The scan lookup of a denied rebuild allocates no object per scanned row; its per-lookup scan
   * setup (scope, scan state, chunk) is a constant, so a table twenty times larger allocates at
   * most the scan state's per-batch shells more per lookup.
   */
  @Tag("allocation")
  @Test
  void scanLookupsOfADeniedRebuildAllocateNoObjectPerRow(@TempDir Path tempDir) {
    int smallRows = IndexRebuilder.SCAN_BATCH_ROWS;
    int largeRows = 20 * IndexRebuilder.SCAN_BATCH_ROWS;
    long small = scanLookupBytes(tempDir.resolve("small"), smallRows);
    long large = scanLookupBytes(tempDir.resolve("large"), largeRows);
    long extraBatches = (largeRows - smallRows) / IndexRebuilder.SCAN_BATCH_ROWS;
    AllocationBudget.assertRowCountIndependent(
        "scan lookup of a denied rebuild",
        small,
        large,
        extraBatches * NodeTableScanState.SCAN_STATE_BUDGET_BYTES);
  }

  /** Heap bytes per scan lookup of a present key over a primary-key table of {@code rows} rows. */
  private static long scanLookupBytes(Path dir, int rows) {
    dir.toFile().mkdirs();
    long[] ids = new long[rows];
    for (int i = 0; i < rows; i++) {
      ids[i] = i * 7919L;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("scan-lookup-" + rows)
            .column(
                "id",
                SyntheticScanTable.INT64_TYPE,
                ids,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(dir);
    MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
    IndexInfo info = primaryInfo(SyntheticScanTable.INT64_TYPE.physicalCode());
    try (MemoryScope scope = MemoryScope.create("scan-lookup-" + rows, ScopeRole.QUERY);
        IndexReadContext context = new IndexReadContext(governor);
        ValueVector key = IndexStoreSmokeTest.longVector(governor, scope, (rows - 1) * 7919L)) {
      NodeTable table = opened.table();
      StorageIndex.Visibility visible = StorageIndex.Visibility.all();
      var snapshot = TestReads.snapshot(table);
      assertEquals(
          rows - 1,
          IndexScanLookup.lookupPrimary(snapshot, info, table, scope, key, 0, visible, context));
      return AllocationBudget.bytesPerIteration(
          50,
          20,
          () ->
              IndexScanLookup.lookupPrimary(
                  snapshot, info, table, scope, key, 0, visible, context));
    } finally {
      opened.file().close();
    }
  }

  @Test
  void heapObjectsDoNotScaleWithEntries(@TempDir Path tempDir) {
    Built small = buildPrimary(tempDir.resolve("small"), 1_000);
    Built large = buildPrimary(tempDir.resolve("large"), 100_000);
    try {
      HeapShape smallShape = HeapShape.of(small.index);
      HeapShape largeShape = HeapShape.of(large.index);
      assertEquals(smallShape.objects, largeShape.objects, "heap objects of a rebuilt index");
      assertEquals(
          smallShape.primitiveArrayBytes,
          largeShape.primitiveArrayBytes,
          "heap primitive-array bytes of a rebuilt index");
      long smallDerived = small.manager.status().pool(MemoryPool.DERIVED).currentBytes();
      long largeDerived = large.manager.status().pool(MemoryPool.DERIVED).currentBytes();
      assertEquals(small.index.residency().bytes(), smallDerived);
      assertEquals(large.index.residency().bytes(), largeDerived);
      assertTrue(largeDerived > 50 * smallDerived, smallDerived + " vs " + largeDerived);
    } finally {
      small.close();
      large.close();
    }
  }

  private static IndexInfo primaryInfo(int physicalCode) {
    return new IndexInfo("_PK", "HASH", 0, List.of(0), List.of(physicalCode), true, true);
  }

  private static Built buildPrimary(Path dir, int rows) {
    dir.toFile().mkdirs();
    long[] ids = new long[rows];
    for (int i = 0; i < rows; i++) {
      ids[i] = i * 7919L;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("pk-" + rows)
            .column(
                "id",
                SyntheticScanTable.INT64_TYPE,
                ids,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(dir);
    MemoryManager manager = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(10));
    MemoryGovernor governor =
        MemoryGovernor.child(
            manager, MemoryPool.DERIVED, "rebuilt indexes", 1L << 30, 0, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("rebuilt-heap-" + rows, ScopeRole.QUERY);
    OwnedIndex index =
        IndexRebuilder.rebuild(
            TestReads.snapshot(opened.table()),
            primaryInfo(SyntheticScanTable.INT64_TYPE.physicalCode()),
            opened.table(),
            governor,
            scope,
            new IndexMetrics());
    return new Built(opened, manager, governor, scope, index);
  }

  private record Built(
      SyntheticScanTable.Opened opened,
      MemoryManager manager,
      MemoryGovernor governor,
      MemoryScope scope,
      OwnedIndex index) {
    void close() {
      index.release();
      scope.close();
      governor.close();
      opened.file().close();
      assertEquals(0, manager.totalBytes());
    }
  }

  /**
   * The heap reachable from one index: every Ladybug4j object and object array is followed field by
   * field; any other object (JDK, Arrow) is counted once and not followed, and primitive arrays
   * contribute their byte length.
   */
  private record HeapShape(long objects, long primitiveArrayBytes) {
    static HeapShape of(Object root) {
      Map<Object, Boolean> seen = new IdentityHashMap<>();
      ArrayDeque<Object> pending = new ArrayDeque<>();
      pending.add(root);
      long objects = 0;
      long primitiveBytes = 0;
      while (!pending.isEmpty()) {
        Object current = pending.poll();
        if (seen.put(current, Boolean.TRUE) != null) {
          continue;
        }
        objects++;
        Class<?> type = current.getClass();
        if (type.isArray()) {
          if (type.getComponentType().isPrimitive()) {
            primitiveBytes += (long) Array.getLength(current) * width(type.getComponentType());
          } else {
            for (Object element : (Object[]) current) {
              if (element != null) {
                pending.add(element);
              }
            }
          }
          continue;
        }
        if (!type.getName().startsWith(PACKAGE) || type.isEnum()) {
          continue;
        }
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
          for (Field field : c.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
              continue;
            }
            try {
              field.setAccessible(true);
              Object value = field.get(current);
              if (value != null) {
                pending.add(value);
              }
            } catch (ReflectiveOperationException | RuntimeException inaccessible) {
              throw new AssertionError("cannot read " + field, inaccessible);
            }
          }
        }
      }
      return new HeapShape(objects, primitiveBytes);
    }

    private static int width(Class<?> primitive) {
      if (primitive == long.class || primitive == double.class) {
        return 8;
      }
      if (primitive == int.class || primitive == float.class) {
        return 4;
      }
      if (primitive == short.class || primitive == char.class) {
        return 2;
      }
      return 1;
    }
  }
}
