package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import java.util.List;

/**
 * The multiplicity reducer: native {@code MultiplicityReducer} ({@code
 * src/processor/operator/multiplicity_reducer.cpp}). It re-emits each input batch as many times as
 * its multiplicity, each time with multiplicity one, so a following limit or skip counts rows
 * individually. The child's multiplicity is restored before the child is pulled again.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}).
 */
public final class MultiplicityReducer implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final int[] outputScope;
  private final int hash;

  MultiplicityReducer(int id, PhysicalOperator child, int[] outputScope) {
    this.id = id;
    this.child = child;
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.MULTIPLICITY_REDUCER.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.MULTIPLICITY_REDUCER;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    ResultSet resultSet = worker.resultSet();
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    return new StreamingState(id, worker) {
      private long repeated;
      private long savedMultiplicity = 1;

      @Override
      public boolean next() {
        if (repeated == 0) {
          resultSet.setMultiplicity(savedMultiplicity);
          if (!input.getNextTuple()) {
            return false;
          }
          savedMultiplicity = resultSet.multiplicity();
          resultSet.setMultiplicity(1);
        }
        repeated++;
        if (repeated == savedMultiplicity) {
          repeated = 0;
        }
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, 1));
        return true;
      }
    };
  }

  @Override
  public String describe() {
    return "";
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
