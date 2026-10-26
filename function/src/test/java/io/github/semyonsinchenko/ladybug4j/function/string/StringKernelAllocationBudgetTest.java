package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Steady-state budgets of the string kernels: a warmed projection or filter allocates a small
 * per-morsel constant (the input and output views and the write token) that does not grow with the
 * row count, and dispatch plus decision recording allocates nothing, so no string is built per
 * morsel.
 */
class StringKernelAllocationBudgetTest {

  /** The per-morsel constant: two views and one writable-region token, with headroom. */
  private static final long MORSEL_BUDGET_BYTES = 256;

  @Test
  @Timeout(120)
  void warmedProjectionAndFilterStayWithinTheMorselConstant() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("budget", ScopeRole.WORKER)) {
      Batch few = new Batch(16, governor, scope);
      Batch many = new Batch(VectorLayout.DEFAULT_CAPACITY, governor, scope);
      // Warm every loop first, so no measurement sees another loop's JIT transitions.
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        few.projection.run();
        many.projection.run();
        few.filter.run();
        many.filter.run();
      }
      long fewProjection = AllocationBudget.bytesPerIteration(few.projection);
      long manyProjection = AllocationBudget.bytesPerIteration(many.projection);
      long fewFilter = AllocationBudget.bytesPerIteration(few.filter);
      long manyFilter = AllocationBudget.bytesPerIteration(many.filter);
      AllocationBudget.assertRowCountIndependent(
          "string projection morsel", fewProjection, manyProjection, 32);
      AllocationBudget.assertRowCountIndependent("string filter morsel", fewFilter, manyFilter, 32);
      for (long bytes : new long[] {fewProjection, manyProjection, fewFilter, manyFilter}) {
        if (bytes > MORSEL_BUDGET_BYTES) {
          throw new AssertionError(
              "string kernel morsel allocated " + bytes + " bytes; budget " + MORSEL_BUDGET_BYTES);
        }
      }
      assertEquals(0, governor.metrics().snapshot().compactions());
      few.chunk.close();
      many.chunk.close();
    }
  }

  @Test
  @Timeout(60)
  void dispatchAndDecisionRecordingAllocateNothing() {
    StringKernelPolicy policy = new StringKernelPolicy();
    StringKernelMetrics metrics = new StringKernelMetrics();
    AllocationBudget.assertAtMost(
        "policy decision",
        0,
        () ->
            metrics.recordDecision(
                policy.decide(
                    StringKernelPolicy.BASELINE,
                    StringKernelPolicy.Operation.CONTAINS,
                    40,
                    3,
                    SelectionForm.BITMASK,
                    50,
                    10,
                    StringEncodingFact.ASCII,
                    StringEncodingFact.ASCII)));
  }

  /** One chunk with a UTF-8 input and a Boolean output, and its warmed kernel loops. */
  private static final class Batch {
    final DataChunk chunk;
    final Runnable projection;
    final Runnable filter;

    Batch(int rows, MemoryGovernor governor, MemoryScope scope) {
      chunk = DataChunk.create(rows, governor, scope);
      ValueVector input =
          ValueVector.allocate(VectorLayout.utf8(true), rows, chunk.state(), governor, scope);
      ValueVector output =
          ValueVector.allocate(
              VectorLayout.booleanLayout(true), rows, chunk.state(), governor, scope);
      chunk.setVector(0, input);
      chunk.setVector(1, output);
      for (int row = 0; row < rows; row++) {
        String value = "row-" + row + (row % 3 == 0 ? "-abc" : "");
        input.appendUtf8(row, value.getBytes(StandardCharsets.UTF_8));
        if (row % 11 == 5) {
          input.setNull(row);
        }
      }
      input.setBaseAndCount(0, rows);
      StringMorselKernels.Context context =
          new StringMorselKernels.Context(
              new Utf8Constant("abc"),
              StringKernelPolicy.Operation.CONTAINS,
              new StringKernelPolicy(),
              StringKernelPolicy.currentMachineFacts(),
              new StringKernelMetrics());
      projection =
          () -> {
            chunk.selectAll(rows);
            StringMorselKernels.project(
                context, input, chunk.state().selection(), StringEncodingFact.UNKNOWN, output);
          };
      filter =
          () -> {
            chunk.selectAll(rows);
            StringMorselKernels.filter(context, input, chunk, StringEncodingFact.UNKNOWN);
          };
    }
  }
}
