package io.github.semyonsinchenko.ladybug4j.processor;

import java.util.List;

/**
 * Root contract of every implemented physical operator: an immutable prototype holding only plan
 * configuration (data positions, column IDs, expression descriptions, table handles, limits).
 *
 * <p>Native counterpart: {@code src/include/processor/operator/physical_operator.h}. Native copies
 * one mutable operator per thread with {@code copy()}; Ladybug4j splits the shareable and the
 * mutable parts instead. {@link #createSharedState} builds the per-execution state once, before the
 * pipeline's first worker starts; {@link #createLocalState} builds the executable per-worker
 * instance over its child's instance, from the source up to the sink. A prepared plan is therefore
 * executable repeatedly and concurrently.
 *
 * <p>Implementations are the final operator classes of this package; tests add test-only operators
 * (failing, blocking) through the same contract.
 *
 * <p>Lifetime: the prototype is fixed in the physical plan ({@code IMMUTABLE_PLAN}); its runtime
 * state is either worker-local for one task ({@code WORKER_LOCAL}) or execution-shared for one
 * execution ({@code EXECUTION_GLOBAL}). Prototypes cache their hash code and compare by identity of
 * their mapper-assigned ID within one plan.
 */
public interface PhysicalOperator {

  /** The mapper counter value: children before parents, deterministic for one logical plan. */
  int id();

  /** The native operator type name. */
  PhysicalOperatorType type();

  /**
   * The operator's children; {@code children().get(0)} is the pipeline input. A source with a
   * dependency (an accumulated-table scan) lists the dependency's sink as its child.
   */
  List<PhysicalOperator> children();

  /** Whether the operator starts a pipeline. */
  default boolean isSource() {
    return false;
  }

  /**
   * Whether a source produces the same tuples when its pipeline runs again with a fresh shared
   * state: a storage scan within one snapshot does; a scan of an earlier pipeline's state need not.
   */
  default boolean repeatableSource() {
    return false;
  }

  /** Whether the operator ends a pipeline. */
  default boolean isSink() {
    return false;
  }

  /**
   * The most workers a source can keep busy under {@code options}: 1 for single-morsel sources
   * (primary-key scan, dummy scan, simple-aggregate scan), the partition count for a hash-aggregate
   * scan, unbounded otherwise. Native marks single-morsel sources not parallel.
   */
  default int maxParallelism(ExecutionOptions options) {
    return Integer.MAX_VALUE;
  }

  /**
   * The exact work this source hands out in the execution of {@code context}: the rows its morsels
   * cover, read from its installed shared state before any worker starts, or -1 when the source
   * cannot tell. It sets the pipeline's worker count, so it must be exact, never an estimate.
   */
  default long exactWork(ExecutionContext context) {
    return -1;
  }

  /**
   * The operators other than this one whose shared states this operator reads, such as a probe's
   * build or a scan's producing sink. The execution closes a finished shared state after the last
   * pipeline that reads it, so every such read must be declared here; the masks a target reads are
   * known from the plan and need no declaration. Called once when the plan is built.
   */
  default int[] sharedStateReads() {
    return new int[0];
  }

  /**
   * Whether this sink's worker states are spillable consumers: its pipeline then starts only when
   * each worker's consumer can get the minimum run size.
   *
   * @param options the execution's options, for a sink that spills only at some sizes
   */
  default boolean spillable(ExecutionOptions options) {
    return false;
  }

  /**
   * Re-cuts the morsels of this source's installed shared state for {@code workers} workers of a
   * pipeline that may expand: a source handing out fewer morsels than {@code workers} splits them
   * into about {@link Pipeline#SLICES_PER_WORKER} pieces per worker of at least {@code minimumRows}
   * rows each, every source row still in exactly one piece. Called on the coordinator after the
   * shared state is installed and before any worker starts; a source that cannot split keeps its
   * morsels. Returns the morsels the source hands out afterwards, or {@code workers} for a source
   * that does not count them: the pipeline starts no more workers than that.
   */
  default int splitMorsels(ExecutionContext context, int workers, int minimumRows) {
    return workers;
  }

  /** Creates the per-execution shared state, or {@link OperatorSharedState#NONE}. */
  default OperatorSharedState createSharedState(ExecutionContext context) {
    return OperatorSharedState.NONE;
  }

  /**
   * Creates this operator's worker-local instance over {@code child}, its input's instance ({@code
   * null} for a source). On failure nothing created here stays open.
   */
  OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child);

  /** One-line configuration rendering for {@link PhysicalPlan#explain()}. */
  String describe();
}
