package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion.Computed;
import java.util.ArrayList;
import java.util.List;

/**
 * The projection: native {@code Projection} ({@code src/processor/operator/projection.cpp}). It
 * evaluates each computed expression with a worker-local scalar evaluator created once, and folds
 * the selected sizes of the factorization groups that leave scope into the multiplicity, so tuple
 * counts stay exact. Expressions already in scope are not re-evaluated.
 *
 * <p>An unflat result shares the row domain of its input group and is installed at its data
 * position once. A result computed only from flat inputs is a one-row flat vector with its own
 * single-value state; its evaluator-owned chunk is grouped at an operator-owned data position.
 * Nothing is copied.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); evaluators are worker-local.
 */
public final class Projection implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final List<String> expressions;
  private final List<Computed> computed;
  private final int[] discardedGroups;
  private final int[] outputScope;
  private final int hash;

  Projection(
      int id,
      PhysicalOperator child,
      List<String> expressions,
      List<Computed> computed,
      int[] discardedGroups,
      int[] outputScope) {
    this.id = id;
    this.child = child;
    this.expressions = List.copyOf(expressions);
    this.computed = List.copyOf(computed);
    this.discardedGroups = discardedGroups.clone();
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.PROJECTION.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.PROJECTION;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  List<Computed> computed() {
    return computed;
  }

  int[] discardedGroups() {
    return discardedGroups.clone();
  }

  int[] outputScope() {
    return outputScope.clone();
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    List<ExpressionEvaluator> evaluators = new ArrayList<>(computed.size());
    try {
      for (Computed expression : computed) {
        ExpressionEvaluator evaluator =
            ExpressionEvaluators.create(
                expression.description(),
                worker.chunks(),
                worker.parameters(),
                worker.governor(),
                worker.scope());
        evaluators.add(evaluator);
        DataPos target = expression.target();
        if (expression.flat()) {
          DataChunk owned = evaluator.ownedResultChunk();
          if (owned == null || !evaluator.isResultFlat()) {
            throw new IllegalStateException(
                "projection "
                    + expression.description().source().renderedText()
                    + " was mapped flat but evaluates over an unflat row domain");
          }
          int position = worker.appendChunk(owned);
          if (position != target.chunkPosition()) {
            throw new IllegalStateException(
                "operator-owned chunk landed at " + position + ", mapped at " + target);
          }
        } else {
          DataChunk chunk = worker.chunk(target.chunkPosition());
          if (evaluator.isResultFlat() || evaluator.resultVector().state() != chunk.state()) {
            throw new IllegalStateException(
                "projection "
                    + expression.description().source().renderedText()
                    + " does not share the row domain of chunk "
                    + target.chunkPosition());
          }
          chunk.setVector(target.vectorPosition(), evaluator.resultVector());
        }
      }
    } catch (RuntimeException | Error failure) {
      for (int i = evaluators.size() - 1; i >= 0; i--) {
        evaluators.get(i).close();
      }
      throw failure;
    }
    ExpressionEvaluator[] evaluated = evaluators.toArray(ExpressionEvaluator[]::new);
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    ResultSet resultSet = worker.resultSet();
    return new StreamingState(id, worker) {
      private long savedMultiplicity = 1;

      @Override
      public boolean next() {
        resultSet.setMultiplicity(savedMultiplicity);
        if (!input.getNextTuple()) {
          return false;
        }
        savedMultiplicity = resultSet.multiplicity();
        for (ExpressionEvaluator evaluator : evaluated) {
          evaluator.evaluate();
          profile.add(
              QueryProfile.Metric.SCALAR_ROWS,
              operatorId,
              evaluator.resultVector().state().selection().selectedCount());
        }
        if (discardedGroups.length > 0) {
          resultSet.setMultiplicity(
              SelectionEdits.tupleCount(chunks, discardedGroups, savedMultiplicity));
        }
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, resultSet.multiplicity()));
        return true;
      }

      @Override
      public void close() {
        RuntimeException failure = null;
        for (int i = evaluated.length - 1; i >= 0; i--) {
          failure = Cleanup.close(evaluated[i], failure);
        }
        if (failure != null) {
          throw failure;
        }
      }
    };
  }

  @Override
  public String describe() {
    List<String> evaluatedNames = new ArrayList<>();
    for (Computed expression : computed) {
      evaluatedNames.add(
          expression.description().source().renderedText()
              + "->"
              + expression.target().chunkPosition()
              + ":"
              + expression.target().vectorPosition()
              + (expression.flat() ? " flat" : ""));
    }
    return "expressions="
        + expressions
        + " evaluated="
        + evaluatedNames
        + " discardedGroups="
        + java.util.Arrays.toString(discardedGroups);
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
