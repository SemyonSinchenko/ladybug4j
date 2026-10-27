package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * The common {@code getNextTuple} wrapper of every non-sink operator instance: one cancellation
 * check, the inclusive wall time, and the batch count, as native {@code
 * PhysicalOperator::getNextTuple} wraps {@code getNextTuplesInternal}. Everything is per batch.
 */
abstract class StreamingState implements OperatorLocalState {

  final int operatorId;
  final WorkerContext worker;
  final OperatorProfile profile;

  StreamingState(int operatorId, WorkerContext worker) {
    this.operatorId = operatorId;
    this.worker = worker;
    this.profile = worker.profile();
  }

  @Override
  public final boolean getNextTuple() {
    worker.checkCancelled(operatorId);
    long start = System.nanoTime();
    boolean produced;
    try {
      produced = next();
    } catch (QueryExecutionException failure) {
      throw failure;
    } catch (RuntimeException failure) {
      throw QueryExecutionException.failed(failure, operatorId, worker.pipeline().id());
    } finally {
      profile.add(QueryProfile.Metric.TIME_NANOS, operatorId, System.nanoTime() - start);
    }
    if (produced) {
      profile.add(QueryProfile.Metric.BATCHES, operatorId, 1);
    }
    return produced;
  }

  /** Native {@code getNextTuplesInternal}: the next non-empty batch, or {@code false}. */
  abstract boolean next();

  @Override
  public void close() {}
}
