package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * A replacement for the operator instances of one expression-stage region: a backend bound to the
 * region creates one worker-local state that stands for the region's whole operator run. The task
 * builds the operator chain as usual and, at the region's first operator, calls {@link
 * #createLocalState} with the region's input state instead of creating the region's operators.
 *
 * <p>The state must behave exactly as the region's operators would: it produces the same batches,
 * selections, projected vectors, multiplicity, and per-operator {@code SCALAR_ROWS}, {@code
 * SELECTED_ROWS}, and {@code OUTPUT_ROWS}, checks cancellation once per batch, reports a failure as
 * the covered operator whose step failed, and releases everything it owns exactly once when closed.
 * The region's operators are not created at all.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: shared read-only by every worker of an execution ({@code IMMUTABLE_PLAN}); each
 * created state is {@code WORKER_LOCAL}.
 */
public interface RegionStage {

  /**
   * Creates the region's worker-local state over {@code input}, the state of the operator before
   * the region. On failure, nothing created so far stays allocated.
   */
  OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input);
}
