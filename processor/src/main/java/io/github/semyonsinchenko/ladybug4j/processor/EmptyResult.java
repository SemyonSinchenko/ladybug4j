package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.List;

/**
 * The source of a plan proven empty at planning time: native {@code EmptyResult} ({@code
 * src/processor/operator/empty_result.cpp}). It never produces a batch, but installs a vector for
 * every expression of the plan it replaced, so the operators above it (a hash join probing on a
 * carried node, for example) find the vectors they read.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}).
 */
public final class EmptyResult implements PhysicalOperator {

  private final int id;
  private final int hash;
  private final int[] chunkPositions;
  private final int[][] slots;
  private final List<List<VectorLayout>> layouts;

  /**
   * An empty source that installs {@code layouts.get(i)} into slots {@code slots[i]} of chunk
   * {@code chunkPositions[i]}.
   */
  EmptyResult(int id, int[] chunkPositions, int[][] slots, List<List<VectorLayout>> layouts) {
    this.id = id;
    this.hash = 31 * id + PhysicalOperatorType.EMPTY_RESULT.stableCode();
    this.chunkPositions = chunkPositions.clone();
    this.slots = slots.clone();
    this.layouts = List.copyOf(layouts);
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
    for (int i = 0; i < chunkPositions.length; i++) {
      VectorLayouts.installAt(worker.chunk(chunkPositions[i]), slots[i], layouts.get(i), worker);
    }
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
