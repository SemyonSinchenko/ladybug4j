package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinProbe;
import io.github.semyonsinchenko.ladybug4j.processor.join.Intersect;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanRelTable;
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
  private final boolean expands;
  // The extend that expands list slices of the source's replicated heavy ranges, or null.
  private final ScanRelTable listSplitExtend;

  /**
   * The vector capacity of a pipeline that serves bound nodes from an extend or a point lookup:
   * batches of an extend's bound nodes and of lookups get slower with every doubling above it and
   * faster at it.
   */
  public static final int BOUND_NODE_CAPACITY = 1024;

  /**
   * The divisor of {@code rowsPerWorker} for a pipeline that may expand: the default 16,384 rows
   * become 128, so a source of a few thousand rows that fans out (LSQB q3: 1,343 cities, 1.08
   * million joined rows) runs on every thread; its source splits its morsels to match.
   */
  static final int EXPANDING_WORK_DIVISOR = 128;

  /** The pieces per worker a small source of an expanding pipeline splits its morsels into. */
  public static final int SLICES_PER_WORKER = 4;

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
    boolean expanding = false;
    for (PhysicalOperator operator : operators.subList(1, operators.size())) {
      expanding |= expands(operator);
    }
    for (PhysicalOperator operator : operators) {
      bound |= servesBoundNodes(operator.type());
      filtering |= operator instanceof ScanRelTable extend && extend.ownsPredicates();
    }
    this.expands = expanding;
    this.listSplitExtend = listSplitExtend(operators);
    // An extend that owns predicates decodes and filters long edge lists per bound batch and does
    // not gain from smaller batches (gate: temporal class A 1.06 at 1,024).
    this.boundNodeBatches = bound && !filtering;
  }

  /**
   * The extend that expands list slices of this pipeline's node-scan morsels: the first operator
   * after a node-scan source that may expand, if it is an extend that {@linkplain
   * ScanRelTable#splitsLists splits lists} and only filters, projections and flattens precede it;
   * else null. Those keep every replica's bound nodes the same, so the replicas' slices partition
   * every list the source binds.
   */
  private static ScanRelTable listSplitExtend(List<PhysicalOperator> operators) {
    if (!(operators.getFirst() instanceof ScanNodeTable)) {
      return null;
    }
    for (PhysicalOperator operator : operators.subList(1, operators.size())) {
      if (operator instanceof ScanRelTable extend) {
        return extend.splitsLists() ? extend : null;
      }
      if (!(operator instanceof Filter
          || operator instanceof NodeLabelFilter
          || operator instanceof Projection
          || operator instanceof Flatten)) {
        return null;
      }
    }
    return null;
  }

  /**
   * Whether {@code extend} is the extend that expands list slices of this pipeline's morsels; any
   * other extend of the pipeline expands whole lists.
   */
  public boolean slicesListsOf(ScanRelTable extend) {
    return listSplitExtend == extend;
  }

  /** Whether an operator of {@code type} serves bound nodes: an extend or a point lookup. */
  private static boolean servesBoundNodes(PhysicalOperatorType type) {
    return type == PhysicalOperatorType.SCAN_REL_TABLE
        || type == PhysicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP
        || type == PhysicalOperatorType.INDEX_LOOKUP;
  }

  /**
   * Whether {@code operator} may emit more rows than it reads: an extend, an intersect, an unwind,
   * or an inner or left hash-join probe. Mark and count probes emit one row per probe tuple.
   */
  private static boolean expands(PhysicalOperator operator) {
    if (operator instanceof HashJoinProbe probe) {
      return probe.mode() == HashJoinProbe.Mode.INNER || probe.mode() == HashJoinProbe.Mode.LEFT;
    }
    return operator instanceof ScanRelTable
        || operator instanceof Intersect
        || operator instanceof Unwind;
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
  public int workerCount(ExecutionOptions options) {
    if (options.singleWorkerPipelines()) {
      return 1;
    }
    return Math.max(1, Math.min(options.maxThreads(), source().maxParallelism(options)));
  }

  /**
   * The number of workers a task of this pipeline starts once its source's shared state exists:
   * with {@code work}, the rows the source's morsels cover, {@code ceil(work / W)} capped by {@link
   * #workerCount(ExecutionOptions)}, at least one; a negative {@code work}, a source that cannot
   * tell, keeps the bound. {@code W} is {@code rowsPerWorker}, and {@code 1/}{@value
   * #EXPANDING_WORK_DIVISOR} of it for a pipeline with an operator that may emit more rows than it
   * reads, whose work grows with the fan-out rather than the source rows (LSQB q6: 11,000 source
   * persons, 1.67 billion rows).
   */
  public int workerCount(ExecutionOptions options, long work) {
    int bound = workerCount(options);
    if (work < 0) {
      return bound;
    }
    long rowsPerWorker =
        expands
            ? Math.max(1, options.rowsPerWorker() / EXPANDING_WORK_DIVISOR)
            : options.rowsPerWorker();
    long needed = work / rowsPerWorker + (work % rowsPerWorker == 0 ? 0 : 1);
    return (int) Math.max(1, Math.min(bound, needed));
  }

  /**
   * Lets the source of a pipeline that may expand split its morsels for {@code workers} workers
   * (see {@link PhysicalOperator#splitMorsels}); a piece holds at least half the expanding rows per
   * worker; a node scan whose first extend splits lists chooses between list replicas and slices
   * (see {@link ScanNodeTable#spreadFanOut}). Returns the workers to start: {@code workers}, capped
   * by the morsels the source hands out afterwards, at least one. Called after the source's shared
   * state is installed, before any worker starts.
   */
  int splitSourceMorsels(ExecutionContext context, int workers) {
    if (!expands || workers <= 1) {
      return workers;
    }
    int minimumRows = Math.max(1, context.options().rowsPerWorker() / EXPANDING_WORK_DIVISOR / 2);
    int morsels =
        listSplitExtend != null
            ? ((ScanNodeTable) source())
                .spreadFanOut(context, workers, minimumRows, listSplitExtend)
            : source().splitMorsels(context, workers, minimumRows);
    return Math.max(1, Math.min(workers, morsels));
  }

  /** Whether an operator after the source may emit more rows than it reads. */
  public boolean expands() {
    return expands;
  }
}
