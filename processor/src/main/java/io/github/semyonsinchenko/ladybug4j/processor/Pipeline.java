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
  private final boolean boundNodeBatches;

  /**
   * The vector capacity of a pipeline that serves bound nodes from an extend or a point lookup
   * (change 151.4): batches of an extend's bound nodes and of lookups get slower with every
   * doubling above it and faster at it (changes 135.23 and 150.0).
   */
  public static final int BOUND_NODE_CAPACITY = 1024;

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
    boolean bound = false;
    boolean filtering = false;
    for (PhysicalOperator operator : operators) {
      bound |= servesBoundNodes(operator.type());
      filtering |= operator instanceof ScanRelTable extend && extend.ownsPredicates();
    }
    // An extend that owns predicates decodes and filters long edge lists per bound batch and does
    // not gain from smaller batches (change 151.4 gate: temporal class A 1.06 at 1,024).
    this.boundNodeBatches = bound && !filtering;
  }

  /** Whether an operator of {@code type} serves bound nodes: an extend or a point lookup. */
  private static boolean servesBoundNodes(PhysicalOperatorType type) {
    return type == PhysicalOperatorType.SCAN_REL_TABLE
        || type == PhysicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP
        || type == PhysicalOperatorType.INDEX_LOOKUP;
  }

  /**
   * Whether this pipeline serves bound nodes from an extend or a point lookup and no extend of it
   * owns predicates.
   */
  public boolean boundNodeBatches() {
    return boundNodeBatches;
  }

  /**
   * The vector capacity of this pipeline's chunks under an execution capacity of {@code
   * executionCapacity}: {@link #BOUND_NODE_CAPACITY} for a pipeline that serves bound nodes, when
   * smaller, and the execution capacity otherwise. A plan fact, decided at mapping; no estimate.
   */
  public int vectorCapacity(int executionCapacity) {
    return boundNodeBatches ? Math.min(BOUND_NODE_CAPACITY, executionCapacity) : executionCapacity;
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
   * with {@code work}, the rows the source's morsels cover, {@code ceil(work / rowsPerWorker)}
   * capped by {@link #workerCount(ExecutionOptions)}, at least one (change 128, design D1); a
   * negative {@code work}, a source that cannot tell, keeps the bound.
   */
  int workerCount(ExecutionOptions options, long work) {
    int bound = workerCount(options);
    if (work < 0) {
      return bound;
    }
    long needed = work / options.rowsPerWorker() + (work % options.rowsPerWorker() == 0 ? 0 : 1);
    return (int) Math.max(1, Math.min(bound, needed));
  }
}
