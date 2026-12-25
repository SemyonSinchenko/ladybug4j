package io.github.semyonsinchenko.ladybug4j.processor;

import java.util.List;

/**
 * The source of a plan proven empty at planning time: native {@code EmptyResult} ({@code
 * src/processor/operator/empty_result.cpp}). It never produces a batch.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}).
 */
public final class EmptyResult implements PhysicalOperator {

  private final int id;
  private final int hash;

  EmptyResult(int id) {
    this.id = id;
    this.hash = 31 * id + PhysicalOperatorType.EMPTY_RESULT.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.EMPTY_RESULT;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of();
  }

  @Override
  public boolean isSource() {
    return true;
  }

  @Override
  public boolean repeatableSource() {
    return true;
  }

  @Override
  public int maxParallelism(ExecutionOptions options) {
    return 1;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
    return new StreamingState(id, worker) {
      @Override
      public boolean next() {
        return false;
      }
    };
  }

  @Override
  public String describe() {
    return "no rows";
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
