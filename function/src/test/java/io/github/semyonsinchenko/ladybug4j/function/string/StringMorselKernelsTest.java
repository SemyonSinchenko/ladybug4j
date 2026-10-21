package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.*;

import io.github.semyonsinchenko.ladybug4j.common.memory.*;
import io.github.semyonsinchenko.ladybug4j.common.vector.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StringMorselKernelsTest {
  @Test
  void allBitmaskAndIndexedSelectionsPreserveTheSameLogicalRowsOrderAndValidity() {
    try (Fixture f = new Fixture(6)) {
      for (int i = 0; i < 6; i++) f.input.appendUtf8(i, (i % 2 == 0 ? "alpha" : "beta").getBytes());
      f.input.setNull(3);
      f.input.setBaseAndCount(0, 6);
      try (SelectionVector all = SelectionVector.all(1, 5);
          SelectionVector bits =
              SelectionVector.bitmask(new long[] {0b11_1110}, 5, 6, f.governor, f.scope);
          SelectionVector indexed =
              SelectionVector.indexed(new int[] {1, 2, 3, 4, 5}, 6, f.governor, f.scope)) {
        ValueVector allOut = f.output(5);
        ValueVector bitsOut = f.output(5);
        ValueVector indexedOut = f.output(5);
        StringMorselKernels.EncodingFacts facts = new StringMorselKernels.EncodingFacts();
        StringMorselKernels.evaluate(
            f.morsel(
                all,
                allOut,
                facts,
                1,
                StringKernelPolicy.scalarEverywhere(),
                new StringKernelMetrics()));
        StringMorselKernels.evaluate(
            f.morsel(bits, bitsOut, facts, 1, new StringKernelPolicy(), new StringKernelMetrics()));
        StringMorselKernels.evaluate(
            f.morsel(
                indexed,
                indexedOut,
                facts,
                1,
                new StringKernelPolicy(),
                new StringKernelMetrics()));
        assertOutput(
            allOut,
            new boolean[] {true, true, false, true, true},
            new boolean[] {true, true, false, true, true});
        assertSameOutput(allOut, bitsOut);
        assertSameOutput(allOut, indexedOut);
        allOut.close();
        bitsOut.close();
        indexedOut.close();
      }
    }
  }

  @Test
  void overlappingOutputWriterRejectsBeforePublication() {
    try (Fixture f = new Fixture(1);
        SelectionVector all = SelectionVector.all(0, 1)) {
      f.input.appendUtf8(0, "alpha".getBytes());
      f.input.setBaseAndCount(0, 1);
      ValueVector output = f.output(1);
      try (WritableRegion ignored = output.openWrite()) {
        assertThrows(
            IllegalStateException.class,
            () ->
                StringMorselKernels.evaluate(
                    f.morsel(
                        all,
                        output,
                        new StringMorselKernels.EncodingFacts(),
                        1,
                        new StringKernelPolicy(),
                        new StringKernelMetrics())));
        assertEquals(0, output.count());
      }
      output.close();
    }
  }

  @Test
  void selectionCannotReadBeyondPublishedMorsel() {
    try (Fixture f = new Fixture(4);
        SelectionVector selection = SelectionVector.all(0, 4)) {
      f.input.appendUtf8(0, "a".getBytes());
      f.input.appendUtf8(1, "b".getBytes());
      f.input.setBaseAndCount(0, 2);
      ValueVector out = f.output(4);
      out.setBaseAndCount(0, 2);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              StringMorselKernels.evaluate(
                  f.morsel(
                      selection,
                      out,
                      new StringMorselKernels.EncodingFacts(),
                      1,
                      new StringKernelPolicy(),
                      new StringKernelMetrics())));
      assertEquals(0, out.count());
      out.close();
    }
  }

  @Test
  void encodingFactsRefreshWhenBatchGenerationChanges() {
    try (Fixture f = new Fixture(1)) {
      f.input.appendUtf8(0, "ascii".getBytes());
      f.input.setBaseAndCount(0, 1);
      StringMorselKernels.EncodingFacts facts = new StringMorselKernels.EncodingFacts();
      assertEquals(StringEncodingFact.ASCII, facts.fact(f.input, 1));
      f.chunk.reset(1);
      f.input.appendUtf8(0, "é".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      f.input.setBaseAndCount(0, 1);
      assertEquals(StringEncodingFact.VALID_UTF8_NON_ASCII, facts.fact(f.input, 2));
    }
  }

  @Test
  void encodingFactsRetainOnlyTheCurrentVector() {
    StringMorselKernels.EncodingFacts facts = new StringMorselKernels.EncodingFacts();
    try (Fixture first = new Fixture(1);
        Fixture second = new Fixture(1)) {
      first.input.appendUtf8(0, "ascii".getBytes());
      first.input.setBaseAndCount(0, 1);
      second.input.appendUtf8(0, "other".getBytes());
      second.input.setBaseAndCount(0, 1);
      facts.fact(first.input, 1);
      facts.fact(second.input, 1);
      assertEquals(1, facts.size());
    }
  }

  @Test
  void cancellationBetweenMorselsStopsInvocationAndPublication() {
    try (Fixture f = new Fixture(1);
        SelectionVector selection = SelectionVector.all(0, 1)) {
      f.input.appendUtf8(0, "alpha".getBytes());
      f.input.setBaseAndCount(0, 1);
      ValueVector first = f.output(1);
      ValueVector second = f.output(1);
      AtomicInteger checks = new AtomicInteger();
      AtomicInteger published = new AtomicInteger();
      StringMorselKernels.EncodingFacts facts = new StringMorselKernels.EncodingFacts();
      List<StringMorselKernels.Morsel> morsels =
          List.of(
              f.morsel(
                  selection, first, facts, 1, new StringKernelPolicy(), new StringKernelMetrics()),
              f.morsel(
                  selection,
                  second,
                  facts,
                  1,
                  new StringKernelPolicy(),
                  new StringKernelMetrics()));
      int count =
          StringMorselKernels.evaluateMorsels(
              morsels, () -> checks.getAndIncrement() > 0, ignored -> published.incrementAndGet());
      assertEquals(1, count);
      assertEquals(1, published.get());
      assertEquals(0, second.count());
      first.close();
      second.close();
    }
  }

  @Test
  void identicalEvaluationsReportIdenticalCounters() {
    try (Fixture f = new Fixture(2);
        SelectionVector all = SelectionVector.all(0, 2)) {
      f.input.appendUtf8(0, "abcdefghijklmnopqrstuvwxyz".repeat(3).getBytes());
      f.input.appendUtf8(1, "abcdefghijklmnopqrstuvwxyz".repeat(3).getBytes());
      f.input.setBaseAndCount(0, 2);
      StringMorselKernels.EncodingFacts facts = new StringMorselKernels.EncodingFacts();
      StringKernelMetrics one = new StringKernelMetrics();
      StringKernelMetrics two = new StringKernelMetrics();
      ValueVector oneOut = f.output(2), twoOut = f.output(2);
      StringMorselKernels.evaluate(f.morsel(all, oneOut, facts, 1, new StringKernelPolicy(), one));
      StringMorselKernels.evaluate(f.morsel(all, twoOut, facts, 1, new StringKernelPolicy(), two));
      assertEquals(one.snapshot(), two.snapshot());
      assertEquals(2, one.snapshot().scalarRows());
      oneOut.close();
      twoOut.close();
    }
  }

  @Test
  void measuredPolicySelectsIntegratedVectorEqualsForDenseNullBearingInput() {
    try (Fixture f = new Fixture(6);
        SelectionVector all = SelectionVector.all(0, 6)) {
      String target = "abcdefghijkl";
      f.input.appendUtf8(0, target.getBytes());
      f.input.appendUtf8(1, "abcdefghijkm".getBytes());
      f.input.appendUtf8(2, target.getBytes());
      f.input.appendUtf8(3, "short".getBytes());
      f.input.appendUtf8(4, target.getBytes());
      f.input.appendUtf8(5, target.getBytes());
      f.input.setNull(2);
      f.input.setBaseAndCount(0, 6);
      ValueVector output = f.output(6);
      StringKernelMetrics metrics = new StringKernelMetrics();
      StringKernelPolicy policy =
          StringKernelPolicy.measuredForTests(
              StringKernelPolicy.currentMachineFacts(),
              StringKernelPolicyTest.vectorRow(StringKernelPolicy.Operation.EQUALS));
      StringMorselKernels.evaluate(
          new StringMorselKernels.Morsel(
              f.input,
              all,
              new Utf8Constant(target),
              StringKernelPolicy.Operation.EQUALS,
              policy,
              StringKernelPolicy.currentMachineFacts(),
              new StringMorselKernels.EncodingFacts(),
              1,
              output,
              metrics));
      assertOutput(
          output,
          new boolean[] {true, false, false, false, true, true},
          new boolean[] {true, true, false, true, true, true});
      assertEquals(5, metrics.snapshot().vectorRows());
      assertEquals(0, metrics.snapshot().scalarRows());
      assertTrue(metrics.snapshot().decisionReason().contains("test-vector-row"));
      output.close();
    }
  }

  @Test
  void measuredPolicyAttributesIntegratedVectorRows() {
    try (Fixture f = new Fixture(1);
        SelectionVector all = SelectionVector.all(0, 1)) {
      f.input.appendUtf8(0, "alpha".getBytes());
      f.input.setBaseAndCount(0, 1);
      ValueVector output = f.output(1);
      StringKernelMetrics metrics = new StringKernelMetrics();
      StringKernelPolicy policy =
          StringKernelPolicy.measuredForTests(
              StringKernelPolicy.currentMachineFacts(),
              StringKernelPolicyTest.vectorRow(StringKernelPolicy.Operation.CONTAINS));
      StringMorselKernels.evaluate(
          f.morsel(all, output, new StringMorselKernels.EncodingFacts(), 1, policy, metrics));
      assertEquals(1, metrics.snapshot().vectorRows());
      assertEquals(0, metrics.snapshot().scalarRows());
      assertTrue(metrics.snapshot().decisionReason().contains("test-vector-row"));
      output.close();
    }
  }

  @Test
  void slicedInputUsesTranslatedOffsetsWithWholeColumnBinding() {
    try (Fixture f = new Fixture(4);
        SelectionVector all = SelectionVector.all(0, 2)) {
      f.input.appendUtf8(0, "skip".getBytes());
      f.input.appendUtf8(1, "alpha".getBytes());
      f.input.appendUtf8(2, "bet".getBytes());
      f.input.appendUtf8(3, "skip".getBytes());
      f.input.setBaseAndCount(0, 4);
      try (ValueVector slice = f.input.slice(1, 2);
          ValueVector output = f.output(2)) {
        StringMorselKernels.evaluate(
            new StringMorselKernels.Morsel(
                slice,
                all,
                new Utf8Constant("a"),
                StringKernelPolicy.Operation.CONTAINS,
                new StringKernelPolicy(),
                StringKernelPolicy.currentMachineFacts(),
                new StringMorselKernels.EncodingFacts(),
                1,
                output,
                new StringKernelMetrics()));
        assertTrue(output.getBoolean(0));
        assertFalse(output.getBoolean(1));
      }
    }
  }

  @Test
  void failedFactConfirmationDoesNotLeaveAStaleCache() {
    try (Fixture valid = new Fixture(1);
        Fixture broken = new Fixture(1)) {
      valid.input.appendUtf8(0, "ascii".getBytes());
      valid.input.setBaseAndCount(0, 1);
      broken.input.appendUtf8(0, "other".getBytes());
      broken.input.setBaseAndCount(0, 1);
      StringMorselKernels.EncodingFacts facts = new StringMorselKernels.EncodingFacts();
      assertEquals(StringEncodingFact.ASCII, facts.fact(valid.input, 1));
      broken.input.close();
      assertThrows(IllegalStateException.class, () -> facts.fact(broken.input, 1));
      assertThrows(IllegalStateException.class, () -> facts.fact(broken.input, 1));
    }
  }

  @Test
  void nonzeroBaseOutputIsRejectedWithoutResettingTheSlice() {
    try (Fixture f = new Fixture(2);
        SelectionVector all = SelectionVector.all(0, 2);
        ValueVector parent = f.output(2);
        ValueVector slice = parent.slice(1, 1)) {
      f.input.appendUtf8(0, "a".getBytes());
      f.input.appendUtf8(1, "b".getBytes());
      f.input.setBaseAndCount(0, 2);
      StringMorselKernels.Morsel morsel =
          f.morsel(
              all,
              slice,
              new StringMorselKernels.EncodingFacts(),
              1,
              new StringKernelPolicy(),
              new StringKernelMetrics());
      assertThrows(IllegalArgumentException.class, () -> StringMorselKernels.evaluate(morsel));
      assertEquals(1, slice.base());
    }
  }

  private static void assertSameOutput(ValueVector a, ValueVector b) {
    assertEquals(a.count(), b.count());
    for (int i = 0; i < a.count(); i++) {
      assertEquals(a.isNull(i), b.isNull(i));
      if (!a.isNull(i)) assertEquals(a.getBoolean(i), b.getBoolean(i));
    }
  }

  private static void assertOutput(ValueVector o, boolean[] v, boolean[] valid) {
    assertEquals(v.length, o.count());
    for (int i = 0; i < v.length; i++) {
      assertEquals(!valid[i], o.isNull(i));
      if (valid[i]) assertEquals(v[i], o.getBoolean(i));
    }
  }

  private static final class Fixture implements AutoCloseable {
    final MemoryScope scope = MemoryScope.create("morsel", ScopeRole.QUERY);
    final MemoryGovernor governor = new MemoryGovernor(1 << 20, new MemoryMetrics());
    final DataChunk chunk;
    final ValueVector input;

    Fixture(int capacity) {
      chunk = DataChunk.create(capacity, governor, scope);
      input =
          ValueVector.allocate(VectorLayout.utf8(true), capacity, chunk.state(), governor, scope);
      chunk.setVector(0, input);
    }

    ValueVector output(int capacity) {
      return ValueVector.allocate(
          VectorLayout.booleanLayout(true),
          capacity,
          DataChunkState.create(capacity, governor, scope),
          governor,
          scope);
    }

    StringMorselKernels.Morsel morsel(
        SelectionVector s,
        ValueVector out,
        StringMorselKernels.EncodingFacts facts,
        long gen,
        StringKernelPolicy policy,
        StringKernelMetrics metrics) {
      return new StringMorselKernels.Morsel(
          input,
          s,
          new Utf8Constant("a"),
          StringKernelPolicy.Operation.CONTAINS,
          policy,
          StringKernelPolicy.currentMachineFacts(),
          facts,
          gen,
          out,
          metrics);
    }

    public void close() {
      chunk.close();
      scope.close();
    }
  }
}
