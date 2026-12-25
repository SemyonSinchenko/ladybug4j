package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import io.github.semyonsinchenko.ladybug4j.graph.EdgeStep;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.util.List;

/** A scan-slot-owned interpreter predicate over borrowed neighbour and gathered state columns. */
public final class PredicateEdgeStep implements EdgeStep, AutoCloseable {
  private final ExpressionEvaluator evaluator;

  public PredicateEdgeStep(
      ExpressionDescription predicate, DataChunk neighbours, WorkerContext worker) {
    evaluator =
        ExpressionEvaluators.create(
            predicate, List.of(neighbours), worker.parameters(), worker.governor(), worker.scope());
  }

  @Override
  public boolean refine(DataChunk neighbours) {
    return evaluator.select(neighbours);
  }

  @Override
  public void close() {
    evaluator.close();
  }
}
