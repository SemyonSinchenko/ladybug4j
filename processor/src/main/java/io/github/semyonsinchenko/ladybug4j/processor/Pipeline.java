package io.github.semyonsinchenko.ladybug4j.processor;

import java.util.List;

/**
 * One pipeline of a physical plan: a source, zero or more streaming operators, and a sink, cut
 * exactly at sinks as native {@code decomposePlanIntoTask} cuts them ({@code
 * src/processor/processor.cpp}). A sink's materialized output is the source of a dependent
 * pipeline, which lists it among its dependencies.
 *
 * <p>Native counterpart: the operator chain of one {@code ProcessorTask}. Three boundary kinds stay
 * separate: this pipeline boundary, the physical-operator boundary of every operator, and the
 * generated-block regions of {@link #expressionStages()}.
 *
 * <p>Lifetime: pipeline structure is fixed in the physical plan ({@code IMMUTABLE_PLAN}); runtime
 * pipeline state lives for one execution in shared and worker states ({@code EXECUTION_GLOBAL}).
 */
public final class Pipeline {

  private final int id;
  private final List<PhysicalOperator> operators;
  private final List<Pipeline> dependencies;
  private final ResultSetDescriptor descriptor;
  private final List<ExpressionStageRegion> expressionStages;

  Pipeline(
      int id,
      List<PhysicalOperator> operators,
      List<Pipeline> dependencies,
      ResultSetDescriptor descriptor,
      List<ExpressionStageRegion> expressionStages) {
    for (PhysicalOperator operator : operators) {
      if (operator instanceof IterativeSink && operators.size() != 1)
        throw new IllegalStateException(
            "iterative operator " + operator.id() + " must be alone in its pipeline");
    }
    this.id = id;
    this.operators = List.copyOf(operators);
    this.dependencies = List.copyOf(dependencies);
    this.descriptor = descriptor;
    this.expressionStages = List.copyOf(expressionStages);
  }

  /** The pipeline ID: its position in {@link PhysicalPlan#pipelines()}. */
  public int id() {
    return id;
  }

  /** The operators from the source (first) to the sink (last). */
  public List<PhysicalOperator> operators() {
    return operators;
  }

  /** The index of operator {@code operatorId} in {@link #operators()}: 0 for the source. */
  int indexOf(int operatorId) {
    for (int i = 0; i < operators.size(); i++) {
      if (operators.get(i).id() == operatorId) {
        return i;
      }
    }
    throw new IllegalStateException("operator " + operatorId + " is not in pipeline " + id);
  }

  /** The pipeline's source. */
  public PhysicalOperator source() {
    return operators.getFirst();
  }

  /** The pipeline's sink. */
  public PhysicalOperator sink() {
    return operators.getLast();
  }

  /** The pipelines that must finish, and be finalized, before this one starts. */
  public List<Pipeline> dependencies() {
    return dependencies;
  }

  /** The shape of each worker's result set: the sink's descriptor. */
  public ResultSetDescriptor descriptor() {
    return descriptor;
  }

  /** The generated-block regions: maximal runs of adjacent filters and projections. */
  public List<ExpressionStageRegion> expressionStages() {
    return expressionStages;
  }

  /**
   * The number of workers a task of this pipeline starts, before its source's shared state exists:
   * {@code min(maxThreads, source parallelism)}, the upper bound of {@link #workerCount(
   * ExecutionOptions, int)}.
   */
  int workerCount(ExecutionOptions options) {
    if (options.singleWorkerPipelines()) {
      return 1;
    }
    return Math.max(1, Math.min(options.maxThreads(), source().maxParallelism(options)));
  }

  /**
   * The number of workers a task of this pipeline starts once its source's shared state exists:
   * with {@code morsels}, the source's exact morsel count, {@code ceil(morsels /
   * minMorselsPerWorker)} capped by {@link #workerCount(ExecutionOptions)}, at least one (change
   * 124.13, design D2); a negative {@code morsels}, a source that cannot count, keeps the bound.
   */
  int workerCount(ExecutionOptions options, int morsels) {
    int bound = workerCount(options);
    if (morsels < 0) {
      return bound;
    }
    int perWorker = options.minMorselsPerWorker();
    int needed = (int) Math.min(Integer.MAX_VALUE, ((long) morsels + perWorker - 1) / perWorker);
    return Math.max(1, Math.min(bound, needed));
  }
}
