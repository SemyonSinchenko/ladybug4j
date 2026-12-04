package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * A generated stage an operator calls for the per-type row work of one batch (change 136): key
 * hashing, aggregate updates, top-k key encoding. The operator stays a visible physical operator,
 * owns its worker state, and runs the table mechanics itself; the stage reads and writes that state
 * in the layout the operator's interpreted code uses, so a worker may adopt a stage at any morsel
 * boundary. Each operator kind extends this interface with its phase methods.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); it borrows its arguments for one call only,
 * owns at most scratch sized at creation, and releases it exactly once when closed. A {@link
 * Factory} is immutable plan state shared by every worker of an execution ({@code IMMUTABLE_PLAN}).
 */
public interface OperatorStage extends AutoCloseable {

  /** Creates one worker's stage of a compiled operator stage. */
  interface Factory {

    /** The worker's stage; on failure nothing it created stays allocated. */
    OperatorStage create(WorkerContext worker);
  }

  @Override
  void close();
}
