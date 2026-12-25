package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import java.util.List;

/**
 * The predicate filter: native {@code Filter} ({@code src/processor/operator/filter.cpp}). The
 * worker's scalar evaluator, created once over the worker's chunks, refines the selection of the
 * chunk owning the predicate's row domain in place, keeping a bitmask a bitmask; a flat predicate
 * passes or drops the whole batch. Batches left with no selected position are skipped. No vector
 * data is copied and other factorization groups are untouched. An unflat predicate's chunk is a
 * group a flatten may re-emit under several flat tuples, so the filter saves the input selection
 * after each pull and restores it before the next, as native {@code SelVectorOverWriter} does.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the evaluator and saved selection are
 * worker-local.
 */
public final class Filter implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final ExpressionDescription predicate;
  private final int[] outputScope;
  private final int hash;

  Filter(int id, PhysicalOperator child, ExpressionDescription predicate, int[] outputScope) {
    this.id = id;
    this.child = child;
    this.predicate = predicate;
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.FILTER.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.FILTER;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  ExpressionDescription predicate() {
    return predicate;
  }

  int[] outputScope() {
    return outputScope.clone();
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    ExpressionEvaluator evaluator =
        ExpressionEvaluators.create(
            predicate, worker.chunks(), worker.parameters(), worker.governor(), worker.scope());
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    DataChunk selected = null;
    if (!evaluator.isResultFlat()) {
      for (DataChunk chunk : chunks) {
        if (chunk.state() == evaluator.resultVector().state()) {
          selected = chunk;
        }
      }
      if (selected == null) {
        evaluator.close();
        throw new IllegalStateException(
            "filter " + predicate.source().renderedText() + " has no chunk owning its row domain");
      }
    }
    DataChunk selectChunk = selected == null ? chunks[0] : selected;
    // A flat predicate refines nothing, so only an unflat result needs a saved selection.
    SavedSelection saved = selected == null ? null : new SavedSelection(selectChunk.capacity());
    return new StreamingState(id, worker) {
      private boolean edited;

      @Override
      public boolean next() {
        while (true) {
          if (edited) {
            saved.restore(selectChunk);
            edited = false;
          }
          if (!input.getNextTuple()) {
            return false;
          }
          if (saved != null) {
            saved.save(selectChunk);
            edited = true;
          }
          long before = selectChunk.state().selection().selectedCount();
          profile.add(QueryProfile.Metric.SCALAR_ROWS, operatorId, before);
          if (evaluator.select(selectChunk)) {
            profile.add(
                QueryProfile.Metric.SELECTED_ROWS,
                operatorId,
                selectChunk.state().selection().selectedCount());
            profile.add(
                QueryProfile.Metric.OUTPUT_ROWS,
                operatorId,
                SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
            return true;
          }
        }
      }

      @Override
      public void close() {
        evaluator.close();
      }
    };
  }

  @Override
  public String describe() {
    return "predicate=" + predicate.source().renderedText();
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }
}
