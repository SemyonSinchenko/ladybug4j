package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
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
      Batch many = new Batch(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      // Warm every loop first, so no measurement sees another loop's JIT transitions.
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        for (int loop = 0; loop < Batch.LOOPS.length; loop++) {
          few.loops[loop].run();
          many.loops[loop].run();
        }
      }
      for (int loop = 0; loop < Batch.LOOPS.length; loop++) {
        String name = "string " + Batch.LOOPS[loop] + " morsel";
        long fewBytes = AllocationBudget.bytesPerIteration(few.loops[loop]);
        long manyBytes = AllocationBudget.bytesPerIteration(many.loops[loop]);
        AllocationBudget.assertRowCountIndependent(name, fewBytes, manyBytes, 32);
        for (long bytes : new long[] {fewBytes, manyBytes}) {
          if (bytes > MORSEL_BUDGET_BYTES) {
            throw new AssertionError(
                name + " allocated " + bytes + " bytes; budget " + MORSEL_BUDGET_BYTES);
          }
        }
      }
      assertEquals(0, governor.metrics().snapshot().compactions());
      few.close();
      many.close();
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

  /**
   * One chunk with a UTF-8 input, a Boolean output, reusable BITMASK and INDEXED selections, and
   * its warmed scalar kernel loops over ALL, BITMASK, and INDEXED selections.
   */
  private static final class Batch implements AutoCloseable {
    static final String[] LOOPS = {
      "ALL projection",
      "ALL filter",
      "BITMASK projection",
      "BITMASK filter",
      "INDEXED projection",
      "INDEXED filter"
    };

    final DataChunk chunk;
    final SelectionVector bitmask;
    final SelectionVector indexed;
    final Runnable[] loops;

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
      long[] words = new long[(rows + 63) / 64];
      int bitmaskCount = 0;
      int[] positions = new int[(rows + 2) / 3];
      for (int row = 0; row < rows; row++) {
        if (row % 2 == 0) {
          words[row >>> 6] |= 1L << (row & 63);
          bitmaskCount++;
        }
        if (row % 3 == 0) {
          positions[row / 3] = row;
        }
      }
      bitmask = SelectionVector.bitmask(words, bitmaskCount, rows, governor, scope);
      indexed = SelectionVector.indexed(positions, rows, governor, scope);
      StringMorselKernels.Context context =
          new StringMorselKernels.Context(
              new Utf8Constant("abc"),
              StringKernelPolicy.Operation.CONTAINS,
              new StringKernelPolicy(),
              StringKernelPolicy.currentMachineFacts(),
              new StringKernelMetrics());
      Runnable selectAll = () -> chunk.selectAll(rows);
      Runnable selectBitmask = () -> install(bitmask);
      Runnable selectIndexed = () -> install(indexed);
      Runnable[] selects = {selectAll, selectBitmask, selectIndexed};
      loops = new Runnable[LOOPS.length];
      for (int form = 0; form < selects.length; form++) {
        Runnable select = selects[form];
        loops[2 * form] =
            () -> {
              select.run();
              StringMorselKernels.project(
                  context, input, chunk.state().selection(), StringEncodingFact.UNKNOWN, output);
            };
        loops[2 * form + 1] =
            () -> {
              select.run();
              StringMorselKernels.filter(context, input, chunk, StringEncodingFact.UNKNOWN);
            };
      }
    }

    private void install(SelectionVector selection) {
      chunk.setSelection(selection);
      chunk.setCount((int) selection.selectedCount());
    }

    @Override
    public void close() {
      chunk.close();
      bitmask.close();
      indexed.close();
    }
  }
}
