package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.Compaction;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.WritableRegion;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Position-preserving projections, selection-refining filters, and batch-level dispatch. */
class StringMorselKernelsTest {

  @Test
  void allBitmaskAndIndexedProjectionsAgreeInTheInputRowDomain() {
    try (Fixture f = new Fixture(6)) {
      for (int i = 0; i < 6; i++) f.append(i, i % 2 == 0 ? "alpha" : "beta");
      f.input.setNull(3);
      f.input.setBaseAndCount(0, 6);
      try (SelectionVector bits =
              SelectionVector.bitmask(new long[] {0b11_1110}, 5, 6, f.governor, f.scope);
          SelectionVector indexed =
              SelectionVector.indexed(new int[] {1, 2, 3, 4, 5}, 6, f.governor, f.scope)) {
        SelectionVector all = SelectionVector.all(1, 5);
        ValueVector allOut = f.output();
        ValueVector bitsOut = f.output();
        ValueVector indexedOut = f.output();
        f.project(all, allOut, StringKernelPolicy.scalarEverywhere(), new StringKernelMetrics());
        f.project(bits, bitsOut, new StringKernelPolicy(), new StringKernelMetrics());
        f.project(indexed, indexedOut, new StringKernelPolicy(), new StringKernelMetrics());
        for (ValueVector out : List.of(allOut, bitsOut, indexedOut)) {
          assertEquals(6, out.count(), "the output keeps the input row domain");
          assertRows(
              out,
              new int[] {1, 2, 3, 4, 5},
              new boolean[] {true, true, false, true, true},
              new boolean[] {true, true, false, true, true});
        }
        assertEquals(0, f.governor.metrics().snapshot().compactions());
      }
    }
  }

  @Test
  void sparseBitmaskProjectionWritesAtTheSelectedRows() {
    int rows = Limits.DEFAULT_VECTOR_CAPACITY;
    try (Fixture f = new Fixture(rows)) {
      for (int i = 0; i < rows; i++) f.append(i, i == 700 ? "zzz" : "a" + i);
      f.input.setNull(2047);
      f.input.setBaseAndCount(0, rows);
      long[] words = new long[rows / 64];
      for (int row : new int[] {3, 700, 2047}) words[row >>> 6] |= 1L << (row & 63);
      try (SelectionVector bits = SelectionVector.bitmask(words, 3, rows, f.governor, f.scope)) {
        ValueVector out = f.output();
        f.project(bits, out, new StringKernelPolicy(), new StringKernelMetrics());
        assertSame(bits, out.state().selection(), "the output publishes the input selection");
        assertEquals(rows, out.count());
        assertTrue(out.getBoolean(3));
        assertFalse(out.getBoolean(700));
        assertFalse(out.isNull(700));
        assertTrue(out.isNull(2047), "a null input row yields a null output row");
        assertEquals(0, f.governor.metrics().snapshot().compactions());
      }
    }
  }

  @Test
  void filterRefinesAnIndexedSelectionInPlace() {
    try (Fixture f = new Fixture(8)) {
      String[] values = {"xa", "b", "ab", "c", "aa", "d", "ba", "a"};
      for (int i = 0; i < 8; i++) f.append(i, values[i]);
      f.input.setNull(6);
      f.input.setBaseAndCount(0, 8);
      try (SelectionVector indexed =
          SelectionVector.indexed(new int[] {0, 1, 2, 4, 6, 7}, 8, f.governor, f.scope)) {
        f.chunk.setSelection(indexed);
        f.chunk.setCount(6);
        long dataAddress = f.input.dataSnapshot().address();
        StringKernelMetrics metrics = new StringKernelMetrics();
        StringMorselKernels.filter(
            f.context(new StringKernelPolicy(), metrics),
            f.input,
            f.chunk,
            StringEncodingFact.UNKNOWN);
        SelectionVector refined = f.chunk.state().selection();
        assertEquals(SelectionForm.INDEXED, refined.form());
        assertArrayEquals(new int[] {0, 2, 4, 7}, positions(refined));
        assertEquals(4, f.chunk.rowCount());
        f.chunk.validateForPublication();
        assertEquals(dataAddress, f.input.dataSnapshot().address(), "no column bytes moved");
        assertEquals(0, f.governor.metrics().snapshot().compactions());
        assertEquals(5, metrics.snapshot().scalarRows(), "the null row is not evaluated");
      }
    }
  }

  @Test
  void filterRefinesABitmaskSelectionToAscendingIndexedSurvivors() {
    try (Fixture f = new Fixture(130)) {
      for (int i = 0; i < 130; i++) f.append(i, i % 4 == 0 ? "xa" + i : "b" + i);
      f.input.setNull(64);
      f.input.setBaseAndCount(0, 130);
      long[] words = new long[3];
      int[] selected = {0, 3, 4, 8, 63, 64, 65, 68, 128, 129};
      for (int row : selected) words[row >>> 6] |= 1L << (row & 63);
      try (SelectionVector bits =
          SelectionVector.bitmask(words, selected.length, 130, f.governor, f.scope)) {
        f.chunk.setSelection(bits);
        f.chunk.setCount(selected.length);
        StringKernelMetrics metrics = new StringKernelMetrics();
        StringMorselKernels.filter(
            f.context(new StringKernelPolicy(), metrics),
            f.input,
            f.chunk,
            StringEncodingFact.UNKNOWN);
        SelectionVector refined = f.chunk.state().selection();
        assertEquals(SelectionForm.INDEXED, refined.form());
        assertArrayEquals(
            new int[] {0, 4, 8, 68, 128}, positions(refined), "null row 64 does not survive");
        assertEquals(5, f.chunk.rowCount());
        f.chunk.validateForPublication();
        assertEquals(9, metrics.snapshot().scalarRows(), "the null row is not evaluated");
        assertEquals(0, f.governor.metrics().snapshot().compactions());
      }
    }
  }

  @Test
  void filterRejectsANonzeroBaseInputWithoutChangingTheSelection() {
    try (Fixture f = new Fixture(4)) {
      for (int i = 0; i < 4; i++) f.append(i, "a" + i);
      f.input.setBaseAndCount(0, 4);
      try (SelectionVector indexed =
              SelectionVector.indexed(new int[] {0, 1}, 4, f.governor, f.scope);
          ValueVector slice = f.input.slice(1, 2)) {
        f.chunk.setSelection(indexed);
        f.chunk.setCount(2);
        StringKernelMetrics metrics = new StringKernelMetrics();
        assertThrows(
            IllegalArgumentException.class,
            () ->
                StringMorselKernels.filter(
                    f.context(new StringKernelPolicy(), metrics),
                    slice,
                    f.chunk,
                    StringEncodingFact.UNKNOWN));
        assertSame(indexed, f.chunk.state().selection(), "a rejected filter changes nothing");
        assertEquals(2, f.chunk.rowCount());
        assertEquals(0, metrics.snapshot().scalarRows());
        assertEquals(0, metrics.snapshot().bytesExamined());
      }
    }
  }

  @Test
  void filterOverAllNullOrEmptySelectionsExaminesNoBytes() {
    try (Fixture f = new Fixture(4)) {
      for (int i = 0; i < 4; i++) {
        f.append(i, "alpha");
        f.input.setNull(i);
      }
      f.input.setBaseAndCount(0, 4);
      f.chunk.selectAll(4);
      StringKernelMetrics metrics = new StringKernelMetrics();
      StringMorselKernels.Context context = f.context(new StringKernelPolicy(), metrics);
      StringMorselKernels.filter(context, f.input, f.chunk, StringEncodingFact.UNKNOWN);
      assertEquals(0, f.chunk.state().selection().selectedCount());
      StringMorselKernels.filter(context, f.input, f.chunk, StringEncodingFact.UNKNOWN);
      assertEquals(0, f.chunk.state().selection().selectedCount());
      assertEquals(0, metrics.snapshot().bytesExamined());
      assertEquals(0, metrics.snapshot().scalarRows());
    }
  }

  @Test
  void unknownEncodingDispatchesScalarAndExaminesOnlySelectedRows() {
    long[] examined = new long[2];
    for (int variant = 0; variant < 2; variant++) {
      try (Fixture f = new Fixture(6)) {
        for (int i = 0; i < 6; i++) {
          boolean selected = i % 2 == 0;
          // Unselected rows are huge in one variant and empty in the other.
          f.append(i, selected ? "needle-a" : (variant == 0 ? "x".repeat(10_000) : ""));
        }
        f.input.setBaseAndCount(0, 6);
        try (SelectionVector bits =
            SelectionVector.bitmask(new long[] {0b01_0101}, 3, 6, f.governor, f.scope)) {
          StringKernelMetrics metrics = new StringKernelMetrics();
          StringKernelPolicy vectorPolicy =
              StringKernelPolicy.measuredForTests(
                  StringKernelPolicy.currentMachineFacts(),
                  StringKernelPolicyTest.vectorRow(StringKernelPolicy.Operation.CONTAINS));
          f.project(bits, f.output(), vectorPolicy, metrics);
          assertEquals(0, metrics.snapshot().vectorRows(), "UNKNOWN input never runs vector");
          assertEquals(3, metrics.snapshot().scalarRows());
          assertTrue(metrics.snapshot().decisionReason().contains("confirmed ASCII"));
          examined[variant] = metrics.snapshot().bytesExamined();
        }
      }
    }
    assertEquals(examined[1], examined[0], "unselected row bytes were never examined");
  }

  @Test
  void measuredPolicySelectsVectorEqualsForADeclaredAsciiBatch() {
    try (Fixture f = new Fixture(6)) {
      String target = "abcdefghijkl";
      String[] values = {target, "abcdefghijkm", target, "short", target, target};
      for (int i = 0; i < 6; i++) f.append(i, values[i]);
      f.input.setNull(2);
      f.input.setBaseAndCount(0, 6);
      f.chunk.selectAll(6);
      ValueVector output = f.output();
      StringKernelMetrics metrics = new StringKernelMetrics();
      StringKernelPolicy policy =
          StringKernelPolicy.measuredForTests(
              StringKernelPolicy.currentMachineFacts(),
              StringKernelPolicyTest.vectorRow(StringKernelPolicy.Operation.EQUALS));
      StringMorselKernels.project(
          new StringMorselKernels.Context(
              new Utf8Constant(target),
              StringKernelPolicy.Operation.EQUALS,
              policy,
              StringKernelPolicy.currentMachineFacts(),
              metrics),
          f.input,
          f.chunk.state().selection(),
          StringEncodingFact.ASCII,
          output);
      assertRows(
          output,
          new int[] {0, 1, 2, 3, 4, 5},
          new boolean[] {true, false, false, false, true, true},
          new boolean[] {true, true, false, true, true, true});
      assertEquals(5, metrics.snapshot().vectorRows());
      assertEquals(0, metrics.snapshot().scalarRows());
      assertTrue(metrics.snapshot().decisionReason().contains("test-vector-row"));
    }
  }

  @Test
  void decisionsArePrecomputedAndRecordedByReference() {
    StringKernelPolicy policy = new StringKernelPolicy();
    StringKernelPolicy.Decision first =
        policy.decide(
            StringKernelPolicy.BASELINE,
            StringKernelPolicy.Operation.CONTAINS,
            40,
            3,
            SelectionForm.ALL,
            100,
            0,
            StringEncodingFact.ASCII,
            StringEncodingFact.ASCII);
    StringKernelPolicy.Decision second =
        policy.decide(
            StringKernelPolicy.BASELINE,
            StringKernelPolicy.Operation.CONTAINS,
            41,
            3,
            SelectionForm.ALL,
            100,
            0,
            StringEncodingFact.ASCII,
            StringEncodingFact.ASCII);
    assertSame(first, second, "one decision object per matrix row");
    StringKernelMetrics metrics = new StringKernelMetrics();
    metrics.recordDecision(first);
    assertEquals(
        first.reason() + " [" + first.matrixRow() + "]", metrics.snapshot().decisionReason());
    assertEquals("contains-h1-n1-all-null0-smoke-20261026", first.matrixRow());
  }

  @Test
  void overlappingOutputWriterRejectsBeforePublication() {
    try (Fixture f = new Fixture(1)) {
      f.append(0, "alpha");
      f.input.setBaseAndCount(0, 1);
      f.chunk.selectAll(1);
      ValueVector output = f.output();
      try (WritableRegion ignored = output.openWrite()) {
        assertThrows(
            IllegalStateException.class,
            () ->
                f.project(
                    f.chunk.state().selection(),
                    output,
                    new StringKernelPolicy(),
                    new StringKernelMetrics()));
        assertEquals(0, output.count());
      }
    }
  }

  @Test
  void selectionsPastTheInputRowsAreRejected() {
    try (Fixture f = new Fixture(4)) {
      f.append(0, "a");
      f.append(1, "b");
      f.input.setBaseAndCount(0, 2);
      SelectionVector wide = SelectionVector.all(0, 4);
      ValueVector out = f.output();
      out.setBaseAndCount(0, 2);
      assertThrows(
          IllegalArgumentException.class,
          () -> f.project(wide, out, new StringKernelPolicy(), new StringKernelMetrics()));
      assertEquals(0, out.count());
      try (SelectionVector beyond =
          SelectionVector.indexed(new int[] {1, 3}, 4, f.governor, f.scope)) {
        f.chunk.setSelection(beyond);
        f.chunk.setCount(2);
        assertThrows(
            IllegalArgumentException.class,
            () ->
                StringMorselKernels.filter(
                    f.context(new StringKernelPolicy(), new StringKernelMetrics()),
                    f.input,
                    f.chunk,
                    StringEncodingFact.UNKNOWN));
        assertSame(beyond, f.chunk.state().selection(), "a rejected filter changes nothing");
      }
    }
  }

  @Test
  void projectionOutputMustCarryTheProjectedSelection() {
    try (Fixture f = new Fixture(2)) {
      f.append(0, "a");
      f.append(1, "b");
      f.input.setBaseAndCount(0, 2);
      f.chunk.selectAll(2);
      ValueVector foreign =
          ValueVector.allocate(
              VectorLayout.booleanLayout(true),
              2,
              DataChunkState.create(2, f.governor, f.scope),
              f.governor,
              f.scope);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              StringMorselKernels.project(
                  f.context(new StringKernelPolicy(), new StringKernelMetrics()),
                  f.input,
                  f.chunk.state().selection(),
                  StringEncodingFact.UNKNOWN,
                  foreign));
      foreign.close();
    }
  }

  @Test
  void cancellationBetweenMorselsStopsInvocationAndPublication() {
    try (Fixture f = new Fixture(1)) {
      f.append(0, "alpha");
      f.input.setBaseAndCount(0, 1);
      f.chunk.selectAll(1);
      ValueVector first = f.output();
      ValueVector second = f.output();
      AtomicInteger checks = new AtomicInteger();
      AtomicInteger published = new AtomicInteger();
      StringMorselKernels.Context context =
          f.context(new StringKernelPolicy(), new StringKernelMetrics());
      SelectionVector selection = f.chunk.state().selection();
      List<StringMorselKernels.Morsel> morsels =
          List.of(
              new StringMorselKernels.Morsel(
                  context, f.input, selection, StringEncodingFact.UNKNOWN, first),
              new StringMorselKernels.Morsel(
                  context, f.input, selection, StringEncodingFact.UNKNOWN, second));
      int count =
          StringMorselKernels.projectMorsels(
              morsels, () -> checks.getAndIncrement() > 0, ignored -> published.incrementAndGet());
      assertEquals(1, count);
      assertEquals(1, published.get());
      assertEquals(0, second.count());
    }
  }

  @Test
  void identicalEvaluationsReportIdenticalCounters() {
    try (Fixture f = new Fixture(2)) {
      f.append(0, "abcdefghijklmnopqrstuvwxyz".repeat(3));
      f.append(1, "abcdefghijklmnopqrstuvwxyz".repeat(3));
      f.input.setBaseAndCount(0, 2);
      f.chunk.selectAll(2);
      StringKernelMetrics one = new StringKernelMetrics();
      StringKernelMetrics two = new StringKernelMetrics();
      SelectionVector all = f.chunk.state().selection();
      f.project(all, f.output(), new StringKernelPolicy(), one);
      f.project(all, f.output(), new StringKernelPolicy(), two);
      assertEquals(one.snapshot(), two.snapshot());
      assertEquals(2, one.snapshot().scalarRows());
    }
  }

  @Test
  void slicedInputUsesTranslatedOffsets() {
    try (Fixture f = new Fixture(4)) {
      String[] values = {"skip", "alpha", "bet", "skip"};
      for (int i = 0; i < 4; i++) f.append(i, values[i]);
      f.input.setBaseAndCount(0, 4);
      f.chunk.selectAll(2);
      try (ValueVector slice = f.input.slice(1, 2)) {
        ValueVector output = f.output();
        StringMorselKernels.project(
            f.context(new StringKernelPolicy(), new StringKernelMetrics()),
            slice,
            f.chunk.state().selection(),
            StringEncodingFact.UNKNOWN,
            output);
        assertTrue(output.getBoolean(0));
        assertFalse(output.getBoolean(1));
      }
    }
  }

  @Test
  void nonzeroBaseOutputIsRejectedWithoutResettingTheSlice() {
    try (Fixture f = new Fixture(2)) {
      f.append(0, "a");
      f.append(1, "b");
      f.input.setBaseAndCount(0, 2);
      f.chunk.selectAll(2);
      ValueVector parent = f.output();
      try (ValueVector slice = parent.slice(1, 1)) {
        assertThrows(
            IllegalArgumentException.class,
            () ->
                f.project(
                    f.chunk.state().selection(),
                    slice,
                    new StringKernelPolicy(),
                    new StringKernelMetrics()));
        assertEquals(1, slice.base());
      }
    }
  }

  @Test
  void explicitCompactionIsCountedAndPreservesSelectedValues() {
    try (Fixture f = new Fixture(8)) {
      for (int i = 0; i < 8; i++) f.append(i, i % 3 == 0 ? "has-a" : "none");
      f.input.setNull(6);
      f.input.setBaseAndCount(0, 8);
      try (SelectionVector bits =
          SelectionVector.bitmask(new long[] {0b1101_1010}, 5, 8, f.governor, f.scope)) {
        ValueVector sparse = f.output();
        f.project(bits, sparse, new StringKernelPolicy(), new StringKernelMetrics());
        assertEquals(0, f.governor.metrics().snapshot().compactions(), "kernels never compact");
        ValueVector dense =
            ValueVector.allocate(
                VectorLayout.booleanLayout(true),
                8,
                DataChunkState.create(8, f.governor, f.scope),
                f.governor,
                f.scope);
        int rows = Compaction.compact(sparse, bits, dense, f.governor.metrics());
        assertEquals(5, rows);
        MemoryMetrics.Snapshot snapshot = f.governor.metrics().snapshot();
        assertEquals(1, snapshot.compactions());
        assertEquals(5, snapshot.compactedRows());
        assertEquals(1, snapshot.compactedBytes());
        int[] selected = {1, 3, 4, 6, 7};
        for (int i = 0; i < selected.length; i++) {
          assertEquals(sparse.isNull(selected[i]), dense.isNull(i));
          if (!dense.isNull(i)) assertEquals(sparse.getBoolean(selected[i]), dense.getBoolean(i));
        }
        assertTrue(dense.isNull(3), "row 6 was null");
        dense.close();

        ValueVector strings =
            ValueVector.allocate(
                VectorLayout.utf8(true),
                8,
                DataChunkState.create(8, f.governor, f.scope),
                f.governor,
                f.scope);
        Compaction.compact(f.input, bits, strings, f.governor.metrics());
        assertEquals(2, f.governor.metrics().snapshot().compactions());
        // Rows 1, 3, 4, 6, 7 hold "none", "has-a", "none", null "has-a", "none": 4+5+4+5+4 bytes.
        assertEquals(1 + 22, f.governor.metrics().snapshot().compactedBytes());
        assertEquals(
            "has-a",
            new String(
                strings.utf8Bytes(1).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
                StandardCharsets.UTF_8));
        assertTrue(strings.isNull(3));
        strings.close();
      }
    }
  }

  static int[] positions(SelectionVector selection) {
    int[] out = new int[(int) selection.selectedCount()];
    for (int i = 0; i < out.length; i++) out[i] = selection.positionAt(i);
    return out;
  }

  private static void assertRows(ValueVector o, int[] rows, boolean[] values, boolean[] valid) {
    for (int i = 0; i < rows.length; i++) {
      assertEquals(!valid[i], o.isNull(rows[i]), "validity of row " + rows[i]);
      if (valid[i]) assertEquals(values[i], o.getBoolean(rows[i]), "value of row " + rows[i]);
    }
  }

  /** One chunk holding the UTF-8 input and any number of Boolean output columns. */
  private static final class Fixture implements AutoCloseable {
    final MemoryScope scope = MemoryScope.create("morsel", ScopeRole.QUERY);
    final MemoryGovernor governor = new MemoryGovernor(1 << 24, new MemoryMetrics());
    final DataChunk chunk;
    final ValueVector input;

    Fixture(int capacity) {
      chunk = DataChunk.create(capacity, governor, scope);
      input =
          ValueVector.allocate(VectorLayout.utf8(true), capacity, chunk.state(), governor, scope);
      chunk.setVector(0, input);
    }

    void append(int row, String value) {
      input.appendUtf8(row, value.getBytes(StandardCharsets.UTF_8));
    }

    ValueVector output() {
      ValueVector output =
          ValueVector.allocate(
              VectorLayout.booleanLayout(true), chunk.capacity(), chunk.state(), governor, scope);
      chunk.setVector(chunk.vectorSlots(), output);
      return output;
    }

    StringMorselKernels.Context context(StringKernelPolicy policy, StringKernelMetrics metrics) {
      return new StringMorselKernels.Context(
          new Utf8Constant("a"),
          StringKernelPolicy.Operation.CONTAINS,
          policy,
          StringKernelPolicy.currentMachineFacts(),
          metrics);
    }

    /** Installs {@code selection} on the chunk and projects CONTAINS "a" into {@code out}. */
    void project(
        SelectionVector selection,
        ValueVector out,
        StringKernelPolicy policy,
        StringKernelMetrics metrics) {
      if (chunk.state().selection() != selection) {
        chunk.setSelection(selection);
      }
      StringMorselKernels.project(
          context(policy, metrics), input, selection, StringEncodingFact.UNKNOWN, out);
    }

    @Override
    public void close() {
      chunk.close();
      scope.close();
    }
  }
}
