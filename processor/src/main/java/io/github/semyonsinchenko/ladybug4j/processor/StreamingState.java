package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * The common {@code getNextTuple} wrapper of every non-sink operator instance: one cancellation
 * check, one early-completion check, the inclusive wall time of a profiled execution ({@link
 * ExecutionContext#timesOperators}), and the batch count, as native {@code
 * PhysicalOperator::getNextTuple} wraps {@code getNextTuplesInternal}. Everything is per batch.
 * Cancellation keeps priority over early completion; a completed operator returns {@code false}
 * without pulling its input, like natural exhaustion.
 */
public abstract class StreamingState implements OperatorLocalState {

  public final int operatorId;
  public final WorkerContext worker;
  public final OperatorProfile profile;
  final int pipelineIndex;
  private final boolean timed;

  public StreamingState(int operatorId, WorkerContext worker) {
    this.operatorId = operatorId;
    this.worker = worker;
    this.profile = worker.profile();
    this.pipelineIndex = worker.pipeline().indexOf(operatorId);
    this.timed = worker.execution().timesOperators();
  }

  @Override
  public final boolean getNextTuple() {
    worker.checkCancelled(operatorId);
    if (completedEarly()) {
      return false;
    }
    long start = timed ? System.nanoTime() : 0;
    boolean produced;
    try {
      produced = next();
    } catch (QueryExecutionException failure) {
      throw failure;
    } catch (RuntimeException failure) {
      throw QueryExecutionException.failed(failure, operatorId, worker.pipeline().id());
    } finally {
      if (timed) {
        profile.add(QueryProfile.Metric.TIME_NANOS, operatorId, System.nanoTime() - start);
      }
    }
    if (produced) {
      profile.add(QueryProfile.Metric.BATCHES, operatorId, 1);
    }
    return produced;
  }

  /**
   * Whether the pipeline completed early at or above this operator; counts the worker's stop. Also
   * called by sources before each morsel claim inside {@link #next()}.
   */
  public final boolean completedEarly() {
    if (worker.completedAt(pipelineIndex)) {
      profile.add(QueryProfile.Metric.EARLY_COMPLETION_STOPS, operatorId, 1);
      return true;
    }
    return false;
  }

  /** Native {@code getNextTuplesInternal}: the next non-empty batch, or {@code false}. */
  public abstract boolean next();

  @Override
  public void close() {}
}
