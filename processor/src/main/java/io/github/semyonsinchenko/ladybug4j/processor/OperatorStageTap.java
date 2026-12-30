package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * One worker's {@link MeasuredStageTap} over an operator's {@link OperatorStageBinding}, one unit
 * per batch. The caller brackets only the operator's own work of a batch, never its input pull.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); closes its stage exactly once.
 */
public final class OperatorStageTap extends MeasuredStageTap<OperatorStage> {

  /** A tap over {@code operatorId}'s binding in {@code worker}'s execution; inert without one. */
  public OperatorStageTap(WorkerContext worker, int operatorId) {
    super(worker, operatorId, worker.execution().stageBindings().operatorStageAt(operatorId));
  }
}
