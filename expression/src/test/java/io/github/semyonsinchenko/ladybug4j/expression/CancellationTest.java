package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * Cancellation is observed between batches: a multi-batch loop stops at the first check after the
 * request, publishes only whole batches, and the governor and scope return to their baselines once
 * the evaluator and its scope close.
 */
class CancellationTest {

  private static final int ROWS = 128;

  @Test
  void aCancelledLoopStopsBetweenBatchesAndLeavesNothingBehind() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(ROWS);
      DataChunk input = batch.chunk(chunk);
      ValueVector numbers =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, true), ROWS, input.state(), batch.governor, batch.scope);
      batch.add(chunk, numbers);
      long baselineBytes = batch.governor.outstandingBytes();
      int baselineLeases = batch.scope.registeredLeases();

      List<boolean[]> published = new ArrayList<>();
      int[] evaluated = {0};
      BooleanSupplier cancelled = () -> evaluated[0] >= 3;
      try (MemoryScope evaluatorScope = batch.scope.createChild("evaluator", ScopeRole.WORKER)) {
        ExpressionEvaluator evaluator =
            ExpressionEvaluators.create(
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, chunk, 0),
                    literal(LogicalTypeId.INT64, 50L)),
                batch.chunks,
                batch.governor,
                evaluatorScope);
        try {
          for (int round = 0; round < 10; round++) {
            if (cancelled.getAsBoolean()) {
              break;
            }
            input.reset(ROWS);
            for (int row = 0; row < ROWS; row++) {
              numbers.setLong(row, (row * 7L + round * 13L) % 100);
            }
            evaluator.evaluate();
            evaluated[0]++;
            boolean[] result = new boolean[ROWS];
            for (int row = 0; row < ROWS; row++) {
              result[row] = evaluator.resultVector().getBoolean(row);
            }
            published.add(result);
          }
        } finally {
          evaluator.close();
        }
      }
      assertEquals(3, evaluated[0]);
      assertEquals(3, published.size());
      for (int round = 0; round < published.size(); round++) {
        for (int row = 0; row < ROWS; row++) {
          assertEquals((row * 7L + round * 13L) % 100 > 50, published.get(round)[row]);
        }
      }
      assertEquals(baselineBytes, batch.governor.outstandingBytes());
      assertEquals(baselineLeases, batch.scope.registeredLeases());
    }
  }

  /**
   * A failing batch cancels the loop: the filter publishes no refinement for it, the input
   * selection stays as installed, no later batch runs, and closing returns the governor and scope
   * to their baselines.
   */
  @Test
  void aFailedFilterBatchCancelsTheLoopAndLeavesNothingBehind() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(ROWS);
      DataChunk input = batch.chunk(chunk);
      String[] dates = new String[ROWS];
      for (int row = 0; row < ROWS; row++) {
        dates[row] = row % 2 == 0 ? "2020-01-01" : "2018-01-01";
      }
      dates[70] = "1990-13-01";
      batch.add(chunk, TestVectors.strings(input.state(), batch.governor, batch.scope, dates));
      // The chunk's two selection scratches allocate their buffers on first refinement; warm both
      // so the baseline holds them, and only the evaluator's own memory is compared.
      for (int warm = 0; warm < 2; warm++) {
        input.selectAll(ROWS);
        input.selectionWriter().beginIndexed(ROWS, ROWS);
        input.selectionWriter().publishIndexed(0);
      }
      long baselineBytes = batch.governor.outstandingBytes();
      int baselineLeases = batch.scope.registeredLeases();

      // 18000 days is 2019-04-14: the even rows pass, the odd rows do not.
      int[] rowsPerRound = {64, ROWS, 32};
      List<Long> survivors = new ArrayList<>();
      ExpressionEvaluationException failure = null;
      try (MemoryScope evaluatorScope = batch.scope.createChild("evaluator", ScopeRole.WORKER)) {
        ExpressionEvaluator filter =
            ExpressionEvaluators.create(
                call(
                    "GREATER_THAN",
                    call("TO_DATE", ref(LogicalTypeId.STRING, chunk, 0)),
                    literal(LogicalTypeId.DATE, 18000)),
                batch.chunks,
                batch.governor,
                evaluatorScope);
        try {
          for (int rows : rowsPerRound) {
            if (failure != null) {
              break;
            }
            input.selectAll(rows);
            try {
              filter.select(input);
              survivors.add(input.state().selection().selectedCount());
            } catch (ExpressionEvaluationException e) {
              failure = e;
              assertEquals(SelectionForm.ALL, input.state().selection().form());
              assertEquals(ROWS, input.state().selection().selectedCount());
              assertEquals(0, filter.resultVector().count());
            }
          }
        } finally {
          filter.close();
        }
      }
      assertNotNull(failure);
      assertEquals(70, failure.row());
      assertEquals(List.of(32L), survivors);
      assertEquals(baselineBytes, batch.governor.outstandingBytes());
      assertEquals(baselineLeases, batch.scope.registeredLeases());
    }
  }
}
