package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import java.nio.charset.StandardCharsets;
import java.util.List;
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

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
  private final MemoryScope scope = MemoryScope.create("table-column-gather", ScopeRole.QUERY);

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
              table,
              TableColumnGather.Part.PAYLOAD,
              form,
              c,
              refs[0],
              1,
              out,
              ROWS,
              governor.metrics());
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
        List.of(PhysicalTypeId.INTERNAL_ID),
        payloads,
        List.of(),
        0,
        false,
        HashTable.NullKeys.SKIP,
        false,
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
