package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionMapper;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RandomBatch;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Differential checks of the vector evaluators against {@link RowReferenceEvaluator}: per seed, a
 * {@link RandomBatch} is evaluated both ways, and results, validity, filter selections, and first
 * errors must be identical. A failing seed names itself in the assertion message.
 */
final class Differential {

  /** Seeds per shape; raise with {@code -Dladybug4j.differentialSeeds=<n>} for maintainer runs. */
  static final int SEEDS = Integer.getInteger("ladybug4j.differentialSeeds", 200);

  private Differential() {}

  /** What a differential run compared: rows and filter rows, and seeds whose batch failed. */
  record Stats(long rows, long failedSeeds) {}

  /**
   * Checks {@code shape} over {@code seeds} generated batches and returns what it compared. Leaves
   * of {@code shape} must be among the unflat and flat columns. {@code tamper} may rewrite the
   * mapped description, so a test can prove that the harness detects a broken kernel.
   */
  static Stats check(
      BoundExpression shape,
      List<RandomBatch.Column> unflat,
      List<RandomBatch.Column> flat,
      boolean invalidDates,
      int seeds,
      UnaryOperator<ExpressionDescription> tamper) {
    long compared = 0;
    long failedSeeds = 0;
    for (long seed = 0; seed < seeds; seed++) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      try (MemoryScope scope = MemoryScope.create("differential", ScopeRole.WORKER);
          RandomBatch batch =
              RandomBatch.generate(seed, unflat, flat, invalidDates, governor, scope)) {
        ExpressionDescription description =
            tamper.apply(ExpressionMapper.map(shape, name -> resolve(name, unflat, flat)));
        try (ExpressionEvaluator evaluator =
            ExpressionEvaluators.create(description, batch.chunks(), governor, scope)) {
          long rows = compare(shape, batch, evaluator, "seed " + seed + " " + shape.render());
          compared += Math.max(rows, 0);
          failedSeeds += rows < 0 ? 1 : 0;
        }
      }
    }
    return new Stats(compared, failedSeeds);
  }

  private static Optional<DataPos> resolve(
      String name, List<RandomBatch.Column> unflat, List<RandomBatch.Column> flat) {
    for (int i = 0; i < unflat.size(); i++) {
      if (unflat.get(i).uniqueName().equals(name)) {
        return Optional.of(new DataPos(0, i));
      }
    }
    for (int i = 0; i < flat.size(); i++) {
      if (flat.get(i).uniqueName().equals(name)) {
        return Optional.of(new DataPos(1, i));
      }
    }
    return Optional.empty();
  }

  /** The number of compared rows, or {@code -1} when the batch failed as the oracle did. */
  private static long compare(
      BoundExpression shape, RandomBatch batch, ExpressionEvaluator evaluator, String context) {
    RowReferenceEvaluator.BatchOutcome oracle =
        RowReferenceEvaluator.evaluateBatch(shape, batch.rows());
    int[] positions = batch.positions();
    long compared = 0;
    ExpressionEvaluationException failure = null;
    try {
      evaluator.evaluate();
    } catch (ExpressionEvaluationException e) {
      failure = e;
    }
    assertFirstError(oracle, failure, positions, context + " (evaluate)");
    if (failure == null) {
      ValueVector result = evaluator.resultVector();
      for (int i = 0; i < positions.length; i++) {
        int position = evaluator.isResultFlat() ? flatRow(result) : positions[i];
        assertEquals(
            oracle.values().get(i),
            valueAt(result, position, shape.type().id()),
            context + " row " + positions[i]);
        compared++;
      }
    }
    if (shape.type().id() == LogicalTypeId.BOOL) {
      compared += compareFilter(oracle, batch, evaluator, context + " (filter)");
    }
    return failure != null ? -1 : compared;
  }

  private static long compareFilter(
      RowReferenceEvaluator.BatchOutcome oracle,
      RandomBatch batch,
      ExpressionEvaluator evaluator,
      String context) {
    batch.reselect();
    DataChunk chunk = batch.chunks().get(0);
    SelectionVector before = chunk.state().selection();
    int[] positions = batch.positions();
    boolean passed;
    try {
      passed = evaluator.select(chunk);
    } catch (ExpressionEvaluationException e) {
      assertFirstError(oracle, e, positions, context);
      assertSame(before, chunk.state().selection(), context + ": selection replaced");
      assertArrayEquals(positions, TestVectors.positions(chunk.state().selection()), context);
      return 0;
    }
    assertFirstError(oracle, null, positions, context);
    List<Integer> kept = new ArrayList<>();
    for (int i = 0; i < positions.length; i++) {
      if (RowReferenceEvaluator.keeps(oracle.values().get(i))) {
        kept.add(positions[i]);
      }
    }
    if (evaluator.isResultFlat()) {
      // Every row reads the same flat tuple; the selection is left alone.
      assertSame(before, chunk.state().selection(), context);
      if (positions.length > 0) {
        assertEquals(!kept.isEmpty(), passed, context);
      }
    } else {
      assertArrayEquals(
          kept.stream().mapToInt(Integer::intValue).toArray(),
          TestVectors.positions(chunk.state().selection()),
          context);
      assertEquals(!kept.isEmpty(), passed, context);
    }
    return positions.length;
  }

  private static void assertFirstError(
      RowReferenceEvaluator.BatchOutcome oracle,
      ExpressionEvaluationException failure,
      int[] positions,
      String context) {
    if (!oracle.failed()) {
      if (failure != null) {
        throw new AssertionError(context + ": unexpected " + failure.nativeMessage(), failure);
      }
      return;
    }
    if (failure == null) {
      throw new AssertionError(context + ": expected " + oracle.failure().nativeMessage());
    }
    assertEquals(oracle.failure().nativeMessage(), failure.nativeMessage(), context);
    assertEquals(positions[oracle.failedRow()], failure.row(), context + ": failing row");
  }

  private static int flatRow(ValueVector result) {
    return result.state().selection().lastPosition();
  }

  private static Object valueAt(ValueVector result, int position, LogicalTypeId type) {
    if (result.isNull(position)) {
      return null;
    }
    return switch (type) {
      case BOOL -> result.getBoolean(position);
      case INT64 -> result.getLong(position);
      case DATE -> new RowReferenceEvaluator.Date(result.getInt(position));
      case STRING ->
          new RowReferenceEvaluator.Str(
              result.utf8Bytes(position).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
      case INTERNAL_ID, NODE, REL -> result.getId(position);
      default -> throw new AssertionError("no differential reading of " + type);
    };
  }
}
