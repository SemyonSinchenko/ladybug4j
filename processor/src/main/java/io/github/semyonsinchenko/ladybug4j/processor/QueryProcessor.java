package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * Executes physical plans: native {@code QueryProcessor} ({@code src/processor/processor.cpp}).
 * Pipelines run in dependency order, depth-first and serially as native schedules task
 * dependencies; each dependent pipeline starts only after its dependencies were finalized. At
 * success the root collector's rows move to a result scope and are returned; on any failure,
 * cancellation, or timeout no partial result is returned.
 *
 * <p>Cleanup on every path: workers close their own instances, result sets, and scopes; after the
 * last pipeline the coordinator closes every shared state in reverse operator-ID order. The caller
 * closes the query scope and the transaction. After a join timeout this happens while abandoned
 * workers may still run: their buffers live in shared arenas, so a later access fails instead of
 * touching released memory, and their scopes are reported by the query scope's closure.
 *
 * <p>Lifetime: borrows the database's {@link TaskScheduler}; stateless between executions ({@code
 * EXECUTION_GLOBAL}).
 */
public final class QueryProcessor {

  private final TaskScheduler scheduler;

  public QueryProcessor(TaskScheduler scheduler) {
    if (scheduler == null) {
      throw new IllegalArgumentException("scheduler");
    }
    this.scheduler = scheduler;
  }

  /**
   * Runs {@code plan} once in {@code context}.
   *
   * @return the root collector's rows, owned by the caller until closed
   * @throws QueryExecutionException for the first worker failure or a cancellation
   * @throws ExecutionTimeoutException for the query deadline or a worker that did not stop
   */
  public CollectedTable execute(PhysicalPlan plan, ExecutionContext context) {
    context.start(plan);
    RuntimeException failure = null;
    CollectedTable result = null;
    try {
      if (context.isCancelled()) {
        throw QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, -1);
      }
      for (Pipeline pipeline : plan.pipelines()) {
        new Task(plan, pipeline, context).run(scheduler);
      }
      result = ((ResultCollector.Shared) context.sharedState(plan.root().id())).transferResult();
    } catch (RuntimeException executionFailure) {
      failure = executionFailure;
    }
    OperatorSharedState[] states = context.sharedStates();
    for (int id = states.length - 1; id >= 0; id--) {
      if (states[id] != null) {
        failure = Cleanup.close(states[id], failure);
      }
    }
    if (failure != null) {
      if (result != null) {
        failure = Cleanup.close(result, failure);
      }
      throw failure;
    }
    return result;
  }
}
