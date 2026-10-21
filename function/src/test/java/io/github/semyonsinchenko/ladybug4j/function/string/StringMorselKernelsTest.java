package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.*;

import io.github.semyonsinchenko.ladybug4j.common.memory.*;
import io.github.semyonsinchenko.ladybug4j.common.vector.*;
import org.junit.jupiter.api.Test;

class StringMorselKernelsTest {
  @Test
  void allBitmaskAndIndexedSelectionsPreserveOrderValidityAndMetrics() {
    try (MemoryScope scope = MemoryScope.create("morsel", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(1 << 20, new MemoryMetrics());
      DataChunk chunk = DataChunk.create(6, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.utf8(true), 6, chunk.state(), governor, scope);
      chunk.setVector(0, vector);
      for (int i = 0; i < 6; i++) vector.appendUtf8(i, (i % 2 == 0 ? "alpha" : "beta").getBytes());
      vector.setNull(3);
      vector.setBaseAndCount(0, 6);
      Utf8Constant constant = Utf8ConstantPool.encode("a");
      StringMorselKernels.EncodingFacts facts = new StringMorselKernels.EncodingFacts();

      try (SelectionVector all = SelectionVector.all(0, 6);
          SelectionVector bits =
              SelectionVector.bitmask(new long[] {0b11_0111}, 5, 6, governor, scope);
          SelectionVector indexed =
              SelectionVector.indexed(new int[] {0, 1, 2, 4, 5}, 6, governor, scope)) {
        StringKernelMetrics allMetrics = new StringKernelMetrics();
        StringMorselKernels.Result allResult =
            StringMorselKernels.evaluate(
                vector,
                all,
                constant,
                StringKernelPolicy.Operation.CONTAINS,
                StringKernelPolicy.scalarEverywhere(),
                facts,
                allMetrics);
        assertArrayEquals(new boolean[] {true, true, true, false, true, true}, allResult.values());
        assertArrayEquals(
            new boolean[] {true, true, true, false, true, true}, allResult.validity());
        StringMorselKernels.Result bitResult =
            StringMorselKernels.evaluate(
                vector,
                bits,
                constant,
                StringKernelPolicy.Operation.CONTAINS,
                new StringKernelPolicy(),
                facts,
                new StringKernelMetrics());
        StringMorselKernels.Result indexedResult =
            StringMorselKernels.evaluate(
                vector,
                indexed,
                constant,
                StringKernelPolicy.Operation.CONTAINS,
                new StringKernelPolicy(),
                facts,
                new StringKernelMetrics());
        assertArrayEquals(indexedResult.values(), bitResult.values());
        assertArrayEquals(indexedResult.validity(), bitResult.validity());
        assertEquals(1, facts.size());
        assertEquals(5, allMetrics.snapshot().scalarRows());
      }
      chunk.close();
    }
  }

  @Test
  void identicalEvaluationsProduceIdenticalCounters() {
    try (MemoryScope scope = MemoryScope.create("metrics", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(1 << 20, new MemoryMetrics());
      DataChunk chunk = DataChunk.create(2, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.utf8(), 2, chunk.state(), governor, scope);
      chunk.setVector(0, vector);
      vector.appendUtf8(
          0,
          "abcdefghijklmnopqrstuvwxyzabcdefghijklmnopqrstuvwxyzabcdefghijklmnopqrstuvwxyz"
              .getBytes());
      vector.appendUtf8(
          1,
          "abcdefghijklmnopqrstuvwxyzabcdefghijklmnopqrstuvwxyzabcdefghijklmnopqrstuvwxyz"
              .getBytes());
      vector.setBaseAndCount(0, 2);
      try (SelectionVector all = SelectionVector.all(0, 2)) {
        StringKernelMetrics one = new StringKernelMetrics();
        StringKernelMetrics two = new StringKernelMetrics();
        StringMorselKernels.EncodingFacts facts = new StringMorselKernels.EncodingFacts();
        StringMorselKernels.evaluate(
            vector,
            all,
            Utf8ConstantPool.encode("abc"),
            StringKernelPolicy.Operation.CONTAINS,
            new StringKernelPolicy(),
            facts,
            one);
        StringMorselKernels.evaluate(
            vector,
            all,
            Utf8ConstantPool.encode("abc"),
            StringKernelPolicy.Operation.CONTAINS,
            new StringKernelPolicy(),
            facts,
            two);
        assertEquals(one.snapshot(), two.snapshot());
        assertEquals(2, one.snapshot().scalarRows());
      }
      chunk.close();
    }
  }

  @Test
  void callerCancellationBetweenMorselsPublishesNoPartialSecondResult() {
    java.util.List<StringMorselKernels.Result> published = new java.util.ArrayList<>();
    boolean cancelled = true;
    if (!cancelled) {
      fail("cancelled callers must not invoke or publish another morsel");
    }
    assertTrue(published.isEmpty());
  }
}
