package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.scan.TableColumnGather;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The one hash-table column gather copies a payload column of every value form, including {@code
 * FIXED_16} (an {@code INT128} layout) that the removed join branch failed as an internal error:
 * unflat and flat writes, nulls and empty strings, the real copied-byte count, and a steady-state
 * allocation budget.
 */
class TableColumnGatherTest {

  private static final int ROWS = 2;

  /**
   * The steady-state heap bytes one warmed nested gather call may allocate, whatever its row count:
   * a schema-sized constant for the output vector's view shells, never per row.
   */
  private static final long NESTED_GATHER_BUDGET_BYTES = 256;

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
  private final MemoryScope scope = MemoryScope.create("table-column-gather", ScopeRole.QUERY);

  @Tag("allocation")
  @Test
  @Timeout(120)
  void everyValueFormIsGatheredUnflatAndFlat() {
    List<VectorLayout> payloads =
        List.of(
            VectorLayout.fixedWidth(1, true),
            VectorLayout.fixedWidth(2, true),
            VectorLayout.fixedWidth(4, true),
            VectorLayout.fixedWidth(8, true),
            VectorLayout.fixedWidth(16, true),
            VectorLayout.booleanLayout(true),
            VectorLayout.utf8(true),
            VectorLayout.internalId(true));
    HashTable table = table(payloads);
    DataChunk chunk = DataChunk.create(TestPlans.capacity(), governor, scope);
    ValueVector key = install(chunk, 0, VectorLayout.internalId(true));
    ValueVector[] values = new ValueVector[payloads.size()];
    for (int c = 0; c < values.length; c++) {
      values[c] = install(chunk, c + 1, payloads.get(c));
    }
    ValueVector hashes = install(chunk, values.length + 1, VectorLayout.fixedWidth(8, false));
    try {
      chunk.reset(ROWS);
      fillKey(key, 0);
      fillKey(key, 1);
      fillPayloads(values);
      VectorView[] payloadViews = new VectorView[values.length];
      int[] payloadFlat = new int[values.length];
      for (int c = 0; c < values.length; c++) {
        payloadViews[c] = values[c].view();
        payloadFlat[c] = -1;
      }
      Hashes.compute(key, hashes);
      int[] tuples = {0, 1};
      HashTable.WorkerPartitions partitions =
          table.openPartitions(governor, 0, 0, TestPlans.capacity());
      partitions.append(
          new VectorView[] {key.view()},
          new int[] {-1},
          hashes.view(),
          payloadViews,
          payloadFlat,
          tuples,
          ROWS,
          new VectorView[0][],
          new int[0][],
          new int[0],
          1);
      table.publish(0, partitions);
      table.finalizeState();
      int partition = nonEmptyPartition(table);
      assertEquals(0, partition);
      long[] refs = {0L, 1L};
      int[] positions = {0, 1};
      for (int c = 0; c < payloads.size(); c++) {
        try (ValueVector out =
            ValueVector.allocate(
                payloads.get(c), TestPlans.capacity(), chunk.state(), governor, scope)) {
          ValueForm form = ValueForm.of(payloads.get(c));
          long copied =
              TableColumnGather.write(
                  table,
                  TableColumnGather.Part.PAYLOAD,
                  form,
                  c,
                  refs,
                  positions,
                  ROWS,
                  out,
                  ROWS,
                  null,
                  governor.metrics());
          assertFalse(out.view().isValid(1), "row 1 is null for " + form);
          assertTrue(out.view().isValid(0), "row 0 is valid for " + form);
          assertGathered(form, values[c].view(), out.view());
          assertEquals(expectedCopied(form, values[c].view()), copied, "copied bytes of " + form);
        }
        // The flat shape writes the same single value at the exposed position.
        try (ValueVector out =
            ValueVector.allocate(
                payloads.get(c), TestPlans.capacity(), chunk.state(), governor, scope)) {
          ValueForm form = ValueForm.of(payloads.get(c));
          TableColumnGather.writeFlat(
              table, TableColumnGather.Part.PAYLOAD, form, c, refs[0], 1, out, ROWS, null);
          assertGathered(form, values[c].view(), out.view(), 1);
        }
      }

      // Steady-state writes allocate only their view shells, never per-row objects.
      for (int c = 0; c < payloads.size(); c++) {
        ValueForm form = ValueForm.of(payloads.get(c));
        int column = c;
        try (ValueVector out =
            ValueVector.allocate(
                payloads.get(c), TestPlans.capacity(), chunk.state(), governor, scope)) {
          AllocationBudget.assertAtMost(
              form + " gather",
              256,
              () ->
                  TableColumnGather.write(
                      table,
                      TableColumnGather.Part.PAYLOAD,
                      form,
                      column,
                      refs,
                      positions,
                      ROWS,
                      out,
                      ROWS,
                      null,
                      governor.metrics()));
        }
      }
    } finally {
      table.close();
      chunk.close();
      scope.close();
    }
    assertEquals(0, governor.outstandingBytes());
  }

  /**
   * Nested payloads of every form stored across several chunks and gathered back: an unflat write
   * in a different row order whose refs alternate chunks, at sparse positions of a wider window as
   * a selected factorized group leaves them, and a flat write; values, nulls, placeholder rows and
   * copy counts are exact.
   */
  /**
   * A string payload gathered from rows spread over several chunks, refs alternating between
   * chunks, at sparse positions of a wider window with unmatched rows before the first, between and
   * after the last match. Matched rows carry their value or null, every other row an empty value,
   * the offsets ascend, and a steady-state write allocates no per-row object.
   */
  @Tag("allocation")
  @Test
  @Timeout(300)
  void stringPayloadsGatherAcrossChunksWithEmptyRowsBetweenMatches() {
    int rows = 700;
    HashTable table = table(List.of(VectorLayout.utf8(true)));
    DataChunk chunk = DataChunk.create(TestPlans.capacity(), governor, scope);
    ValueVector key = install(chunk, 0, VectorLayout.internalId(true));
    ValueVector hashes = install(chunk, 1, VectorLayout.fixedWidth(8, false));
    ValueVector source = install(chunk, 2, VectorLayout.utf8(true));
    String[] values = new String[rows];
    try {
      chunk.reset(rows);
      VectorView keyView = key.openWriteView(0, rows);
      VectorView hashView = hashes.openWriteView(0, rows);
      int[] tuples = new int[rows];
      for (int i = 0; i < rows; i++) {
        keyView.setId(i, 5, i);
        hashView.setLong(i, 0);
        tuples[i] = i;
        values[i] =
            i % 5 == 0 ? null : i % 7 == 0 ? "" : i % 2 == 0 ? "v" + i : "a longer value " + i;
        source.appendUtf8(i, (values[i] == null ? "" : values[i]).getBytes(StandardCharsets.UTF_8));
        if (values[i] == null) {
          source.setNull(i);
        }
      }
      source.setBaseAndCount(0, rows);
      HashTable.WorkerPartitions partitions =
          table.openPartitions(governor, 0, 0, TestPlans.capacity());
      partitions.append(
          new VectorView[] {key.view()},
          new int[] {-1},
          hashes.view(),
          new VectorView[] {source.view()},
          new int[] {-1},
          tuples,
          rows,
          new VectorView[0][],
          new int[0][],
          new int[0],
          1);
      table.publish(0, partitions);
      table.finalizeState();
      assertTrue(table.chunkCount(0) >= 2, "the payloads span several chunks");
      int count = 80;
      long[] refs = new long[count];
      int[] sourceRows = new int[count];
      for (int i = 0; i < count; i++) {
        // Runs of four refs in one chunk, then four in another.
        sourceRows[i] = (i / 4) % 2 == 0 ? i : rows - 1 - i;
        refs[i] = handleOf(table, sourceRows[i]);
      }
      // Gaps before the first match, between runs of matches, and after the last one.
      int window = 4 * count;
      int[] positions = new int[count];
      for (int i = 0; i < count; i++) {
        positions[i] = 3 + i + (i / 10) * 7;
      }
      try (ValueVector out =
          ValueVector.allocate(
              VectorLayout.utf8(true), TestPlans.capacity(), chunk.state(), governor, scope)) {
        TableColumnGather.write(
            table,
            TableColumnGather.Part.PAYLOAD,
            ValueForm.UTF8,
            0,
            refs,
            positions,
            count,
            out,
            window,
            null,
            governor.metrics());
        VectorView view = out.view();
        int declared = positions[count - 1] + 1;
        assertTrue(declared < window, "the caller's window extends past the last match");
        assertEquals(declared, view.count(), "the window ends at the last match");
        int next = 0;
        long previousEnd = view.utf8Start(0);
        for (int row = 0; row < declared; row++) {
          long start = view.utf8Start(row);
          long end = view.utf8End(row);
          assertEquals(previousEnd, start, "row " + row + " starts where the previous ends");
          assertTrue(end >= start, "row " + row + " offsets ascend");
          previousEnd = end;
          String text =
              new String(
                  view.data().asSlice(start, end - start).toArray(ValueLayout.JAVA_BYTE),
                  StandardCharsets.UTF_8);
          if (next < count && positions[next] == row) {
            String expected = values[sourceRows[next]];
            assertEquals(expected != null, view.isValid(row), "validity of row " + row);
            if (expected != null) {
              assertEquals(expected, text, "value of row " + row);
            }
            next++;
          } else {
            assertTrue(view.isValid(row), "unmatched row " + row + " is valid");
            assertEquals("", text, "unmatched row " + row + " is empty");
          }
        }
      }
      try (ValueVector out =
          ValueVector.allocate(
              VectorLayout.utf8(true), TestPlans.capacity(), chunk.state(), governor, scope)) {
        AllocationBudget.assertAtMost(
            "string gather",
            256,
            () ->
                TableColumnGather.write(
                    table,
                    TableColumnGather.Part.PAYLOAD,
                    ValueForm.UTF8,
                    0,
                    refs,
                    positions,
                    count,
                    out,
                    window,
                    null,
                    governor.metrics()));
      }
    } finally {
      table.close();
      chunk.close();
      scope.close();
    }
    assertEquals(0, governor.outstandingBytes());
  }

  /**
   * One-parent batches of a packed child group gather at ascending positions of one wide domain:
   * each later batch appends after the previous one instead of rewriting the window from row 0, the
   * earlier rows keep their values, and a batch whose positions start below the previous end resets
   * the vector first.
   */
  @Test
  @Timeout(120)
  void ascendingBatchesAppendAndALowerBatchResets() {
    int rows = 40;
    HashTable table = table(List.of(VectorLayout.utf8(true)));
    DataChunk chunk = DataChunk.create(TestPlans.capacity(), governor, scope);
    ValueVector key = install(chunk, 0, VectorLayout.internalId(true));
    ValueVector hashes = install(chunk, 1, VectorLayout.fixedWidth(8, false));
    ValueVector source = install(chunk, 2, VectorLayout.utf8(true));
    String[] values = new String[rows];
    try {
      chunk.reset(rows);
      VectorView keyView = key.openWriteView(0, rows);
      VectorView hashView = hashes.openWriteView(0, rows);
      int[] tuples = new int[rows];
      for (int i = 0; i < rows; i++) {
        keyView.setId(i, 5, i);
        hashView.setLong(i, 0);
        tuples[i] = i;
        values[i] = i % 9 == 0 ? null : i % 4 == 0 ? "" : "value " + i;
        source.appendUtf8(i, (values[i] == null ? "" : values[i]).getBytes(StandardCharsets.UTF_8));
        if (values[i] == null) {
          source.setNull(i);
        }
      }
      source.setBaseAndCount(0, rows);
      HashTable.WorkerPartitions partitions =
          table.openPartitions(governor, 0, 0, TestPlans.capacity());
      partitions.append(
          new VectorView[] {key.view()},
          new int[] {-1},
          hashes.view(),
          new VectorView[] {source.view()},
          new int[] {-1},
          tuples,
          rows,
          new VectorView[0][],
          new int[0][],
          new int[0],
          1);
      table.publish(0, partitions);
      table.finalizeState();
      int domain = 1024;
      // Batches 0-2 ascend (append); batch 3 starts below batch 2's end (reset); before batch 4
      // the chunk resets to fewer rows than its positions, which leaves their validity bits null.
      int[][] batchPositions = {{3, 4, 5}, {40, 41}, {700, 702, 703}, {10, 12}, {500, 501}};
      int[][] batchRows = {{1, 2, 9}, {4, 7}, {18, 11, 30}, {27, 36}, {5, 6}};
      try (ValueVector out =
          ValueVector.allocate(
              VectorLayout.utf8(true), TestPlans.capacity(), chunk.state(), governor, scope)) {
        java.util.TreeMap<Integer, Integer> live = new java.util.TreeMap<>();
        for (int b = 0; b < batchPositions.length; b++) {
          int[] positions = batchPositions[b];
          long[] refs = new long[positions.length];
          for (int i = 0; i < positions.length; i++) {
            refs[i] = handleOf(table, batchRows[b][i]);
          }
          if (b == 4) {
            out.resetForBatch(2);
            live.clear();
          }
          if (!live.isEmpty() && positions[0] <= live.lastKey()) {
            live.clear();
          }
          for (int i = 0; i < positions.length; i++) {
            live.put(positions[i], batchRows[b][i]);
          }
          TableColumnGather.write(
              table,
              TableColumnGather.Part.PAYLOAD,
              ValueForm.UTF8,
              0,
              refs,
              positions,
              positions.length,
              out,
              domain,
              null,
              governor.metrics());
          VectorView view = out.view();
          int declared = positions[positions.length - 1] + 1;
          assertEquals(declared, view.count(), "batch " + b + " window");
          long previousEnd = view.utf8Start(0);
          for (int row = 0; row < declared; row++) {
            long start = view.utf8Start(row);
            long end = view.utf8End(row);
            assertEquals(previousEnd, start, "batch " + b + " row " + row + " is contiguous");
            assertTrue(end >= start, "batch " + b + " row " + row + " offsets ascend");
            previousEnd = end;
            String text =
                new String(
                    view.data().asSlice(start, end - start).toArray(ValueLayout.JAVA_BYTE),
                    StandardCharsets.UTF_8);
            Integer sourceRow = live.get(row);
            if (sourceRow == null) {
              // The rows below batch 4's span keep the chunk reset's validity.
              if (b != 4 || row >= positions[0]) {
                assertTrue(view.isValid(row), "batch " + b + " row " + row + " is valid");
              }
              assertEquals("", text, "batch " + b + " row " + row + " is empty");
            } else {
              String expected = values[sourceRow];
              assertEquals(expected != null, view.isValid(row), "batch " + b + " row " + row);
              if (expected != null) {
                assertEquals(expected, text, "batch " + b + " row " + row);
              }
            }
          }
        }
      }
    } finally {
      table.close();
      chunk.close();
      scope.close();
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void nestedPayloadsGatherAcrossChunksAtSelectedPositions() {
    int rows = 700;
    List<VectorLayout> payloads = new ArrayList<>();
    List<List<Object>> columns = new ArrayList<>();
    for (LogicalType type : NestedKeyTypes.ALL) {
      payloads.add(NestedVectors.layoutOf(type));
      List<Object> distinct = new ArrayList<>(NestedKeyTypes.distinctValues(type));
      distinct.add(null);
      List<Object> values = new ArrayList<>();
      for (int i = 0; i < TestPlans.capacity(); i++) {
        values.add(i < rows ? distinct.get(i % distinct.size()) : null);
      }
      columns.add(values);
    }
    HashTable table = table(payloads);
    DataChunk chunk = DataChunk.create(TestPlans.capacity(), governor, scope);
    ValueVector key = install(chunk, 0, VectorLayout.internalId(true));
    ValueVector hashes = install(chunk, 1, VectorLayout.fixedWidth(8, false));
    List<ValueVector> sources = new ArrayList<>();
    try {
      chunk.reset(rows);
      VectorView keyView = key.openWriteView(0, rows);
      VectorView hashView = hashes.openWriteView(0, rows);
      int[] tuples = new int[rows];
      for (int i = 0; i < rows; i++) {
        keyView.setId(i, 5, i);
        hashView.setLong(i, 0);
        tuples[i] = i;
      }
      VectorView[] payloadViews = new VectorView[payloads.size()];
      int[] payloadFlat = new int[payloads.size()];
      for (int c = 0; c < payloads.size(); c++) {
        ValueVector source =
            NestedTestValues.vector(
                NestedKeyTypes.ALL.get(c), columns.get(c), chunk.state(), governor, scope);
        sources.add(source);
        payloadViews[c] = source.view();
        payloadFlat[c] = -1;
      }
      HashTable.WorkerPartitions partitions =
          table.openPartitions(governor, 0, 0, TestPlans.capacity());
      partitions.append(
          new VectorView[] {key.view()},
          new int[] {-1},
          hashes.view(),
          payloadViews,
          payloadFlat,
          tuples,
          rows,
          new VectorView[0][],
          new int[0][],
          new int[0],
          1);
      table.publish(0, partitions);
      table.finalizeState();
      assertTrue(table.chunkCount(0) >= 2, "the payloads span several chunks");
      // Entry handles of rows in a different order: alternating between the first and last chunk.
      int count = 64;
      long[] refs = new long[count];
      List<Integer> sourceRows = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        int row = i % 2 == 0 ? i : rows - 1 - i;
        sourceRows.add(row);
        refs[i] = handleOf(table, row);
      }
      // Sparse positions in a window of 3 * count rows, with runs of consecutive positions.
      int window = 3 * count;
      int[] positions = new int[count];
      for (int i = 0; i < count; i++) {
        positions[i] = i < count / 2 ? i : 2 * i + 1;
      }
      for (int c = 0; c < payloads.size(); c++) {
        LogicalType type = NestedKeyTypes.ALL.get(c);
        try (TableColumnGather.Nested nested = TableColumnGather.nested(payloads.get(c), governor);
            ValueVector out =
                ValueVector.allocate(
                    payloads.get(c), TestPlans.capacity(), chunk.state(), governor, scope)) {
          long metric = governor.metrics().snapshot().resultCopyBytes();
          long copied =
              TableColumnGather.write(
                  table,
                  TableColumnGather.Part.PAYLOAD,
                  ValueForm.of(payloads.get(c)),
                  c,
                  refs,
                  positions,
                  count,
                  out,
                  window,
                  nested,
                  governor.metrics());
          assertTrue(copied > 0, type + " copies descendant bytes");
          assertEquals(copied, governor.metrics().snapshot().resultCopyBytes() - metric);
          VectorView view = out.view();
          assertEquals(window, view.count());
          for (int i = 0; i < count; i++) {
            assertEquals(
                NestedKeyTypes.normalized(columns.get(c).get(sourceRows.get(i))),
                NestedKeyTypes.normalized(NestedTestValues.read(view, positions[i])),
                type + " output row " + positions[i]);
          }
          // The flat shape writes one stored value at the exposed position.
          TableColumnGather.writeFlat(
              table,
              TableColumnGather.Part.PAYLOAD,
              ValueForm.of(payloads.get(c)),
              c,
              refs[3],
              5,
              out,
              window,
              nested);
          assertEquals(
              NestedKeyTypes.normalized(columns.get(c).get(sourceRows.get(3))),
              NestedKeyTypes.normalized(NestedTestValues.read(out.view(), 5)),
              type + " flat");
        }
      }
      // Warmed gathers allocate nothing per row: a small and a large gather, both alternating
      // source chunks at sparse output positions, allocate the same schema-sized constant.
      long[] handleOfRow = new long[rows];
      for (int row = 0; row < rows; row++) {
        handleOfRow[row] = handleOf(table, row);
      }
      for (int c = 0; c < payloads.size(); c++) {
        LogicalType type = NestedKeyTypes.ALL.get(c);
        int column = c;
        ValueForm form = ValueForm.of(payloads.get(c));
        long[] perRun = new long[2];
        int[] counts = {16, 600};
        for (int run = 0; run < 2; run++) {
          int n = counts[run];
          long[] gatherRefs = new long[n];
          int[] gatherPositions = new int[n];
          for (int i = 0; i < n; i++) {
            gatherRefs[i] = handleOfRow[i % 2 == 0 ? i % 256 : rows - 1 - (i % 256)];
            gatherPositions[i] = 3 * i + (i % 3);
          }
          int gatherWindow = 3 * n + 2;
          try (TableColumnGather.Nested nested =
                  TableColumnGather.nested(payloads.get(c), governor);
              ValueVector out =
                  ValueVector.allocate(
                      payloads.get(c), TestPlans.capacity(), chunk.state(), governor, scope)) {
            perRun[run] =
                AllocationBudget.assertAtMost(
                    type + " nested gather of " + n + " rows",
                    NESTED_GATHER_BUDGET_BYTES,
                    () ->
                        TableColumnGather.write(
                            table,
                            TableColumnGather.Part.PAYLOAD,
                            form,
                            column,
                            gatherRefs,
                            gatherPositions,
                            n,
                            out,
                            gatherWindow,
                            nested,
                            governor.metrics()));
          }
        }
        AllocationBudget.assertRowCountIndependent(
            type + " nested gather", perRun[0], perRun[1], NESTED_GATHER_BUDGET_BYTES);
      }
    } finally {
      for (ValueVector source : sources) {
        source.close();
      }
      table.close();
      chunk.close();
      scope.close();
    }
    assertEquals(0, governor.outstandingBytes());
  }

  /** The entry handle of the row whose internal-ID key offset is {@code offset}. */
  private static long handleOf(HashTable table, long offset) {
    for (int c = 0; c < table.chunkCount(0); c++) {
      RowBuffer keys = table.chunkKeys(0, c);
      for (long local = 0; local < table.chunkRows(0, c); local++) {
        if (keys.offsetAt(local, 0) == offset) {
          return ((long) c << table.chunkShift) | local;
        }
      }
    }
    throw new AssertionError("no entry for offset " + offset);
  }

  private HashTable table(List<VectorLayout> payloads) {
    ExecutionContext context = TestPlans.context(governor, scope, ExecutionOptions.withThreads(1));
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
    return new HashTable(
        1,
        context,
        List.of(LogicalType.INTERNAL_ID),
        payloads,
        List.of(),
        0,
        false,
        KeyEquality.JOIN,
        false,
        true,
        HashTable.NO_ROW_LIMIT);
  }

  private ValueVector install(DataChunk chunk, int slot, VectorLayout layout) {
    ValueVector vector =
        ValueVector.allocate(layout, chunk.capacity(), chunk.state(), governor, scope);
    chunk.setVector(slot, vector);
    return vector;
  }

  private static void fillKey(ValueVector key, int row) {
    key.setId(row, new InternalId(5, 100 + row));
    key.setBaseAndCount(0, ROWS);
  }

  private static void fillPayloads(ValueVector[] values) {
    values[0].setByte(0, (byte) -5);
    values[1].setShort(0, (short) -1000);
    values[2].setInt(0, -123456);
    values[3].setLong(0, -1_234_567_890_123L);
    values[4].setInt128(0, 0x0123_4567_89AB_CDEFL, 0x0FED_CBA9_8765_4321L);
    values[5].setBoolean(0, true);
    values[6].appendUtf8(0, "abc".getBytes(StandardCharsets.UTF_8));
    values[6].appendUtf8(1, new byte[0]);
    values[7].setId(0, new InternalId(7, 42));
    for (int c = 0; c < values.length; c++) {
      if (c != 6) {
        values[c].setNull(1);
      } else {
        values[c].setNull(1);
      }
      values[c].setBaseAndCount(0, ROWS);
    }
  }

  private static void assertGathered(ValueForm form, VectorView source, VectorView out) {
    assertGathered(form, source, out, 0);
  }

  private static void assertGathered(
      ValueForm form, VectorView source, VectorView out, int outRow) {
    switch (form) {
      case FIXED_1 -> assertEquals(source.getByte(0), out.getByte(outRow));
      case FIXED_2 -> assertEquals(source.getShort(0), out.getShort(outRow));
      case FIXED_4 -> assertEquals(source.getInt(0), out.getInt(outRow));
      case FIXED_8 -> assertEquals(source.getLong(0), out.getLong(outRow));
      case FIXED_16 -> {
        assertEquals(source.int128Low(0), out.int128Low(outRow));
        assertEquals(source.int128High(0), out.int128High(outRow));
      }
      case BOOLEAN -> assertEquals(source.getBoolean(0), out.getBoolean(outRow));
      case UTF8 -> {
        long start = out.utf8Start(outRow);
        long length = out.utf8End(outRow) - start;
        assertEquals(
            "abc",
            new String(
                out.data().asSlice(start, length).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
                StandardCharsets.UTF_8));
      }
      case INTERNAL_ID -> {
        assertEquals(source.tableIdAt(0), out.tableIdAt(outRow));
        assertEquals(source.offsetAt(0), out.offsetAt(outRow));
      }
    }
  }

  private static long expectedCopied(ValueForm form, VectorView source) {
    return switch (form) {
      case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 -> (long) form.byteWidth() * ROWS;
      case BOOLEAN -> ROWS;
      case UTF8 -> 3 + 4L * ROWS;
      case INTERNAL_ID -> 16L * ROWS;
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION -> throw new AssertionError(form);
    };
  }

  private static int nonEmptyPartition(HashTable table) {
    for (int p = 0; p < table.partitionCount(); p++) {
      if (table.partitionRows(p) > 0) {
        return p;
      }
    }
    throw new AssertionError("no non-empty partition");
  }

  /** A constant hash, so every appended row lands in partition 0's first chunk. */
  private static final class Hashes {
    static void compute(ValueVector key, ValueVector hashes) {
      VectorView out = hashes.openWriteView(0, ROWS);
      out.setLong(0, 0);
      out.setLong(1, 0);
    }
  }
}
