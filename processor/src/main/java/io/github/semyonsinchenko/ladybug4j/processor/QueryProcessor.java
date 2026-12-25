package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.processor.result.ArrowResultFormat;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultStream;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
import java.util.List;

/**
 * Executes physical plans: native {@code QueryProcessor} ({@code src/processor/processor.cpp}).
 * Pipelines below the root run in dependency order, depth-first and serially on the calling thread
 * as native schedules task dependencies; each dependent pipeline starts only after its dependencies
 * were finalized. The root pipeline then streams its result batches through a bounded hand-off to
 * the returned {@link ResultStream}, without a waiting coordinator; see {@link StreamingTask}. On
 * any failure, cancellation, or timeout no further batch is delivered.
 *
 * <p>Cleanup on every path: workers close their own instances, result sets, and scopes; the thread
 * that ends production closes every shared state in reverse operator-ID order and then runs the
 * caller's {@link ProductionEnd}, which closes the query scope and the transaction. After a join
 * timeout this happens while abandoned workers may still run: their buffers live in shared arenas,
 * so a later access fails instead of touching released memory, and their scopes are reported by the
 * query scope's closure.
 *
 * <p>Lifetime: borrows the database's {@link TaskScheduler}; stateless between executions ({@code
 * EXECUTION_GLOBAL}).
 */
public final class QueryProcessor {

  /**
   * The caller's part of ending production, run exactly once on the thread that ends it: by
   * completion, failure, cancellation, or timeout, possibly a worker or a cancelling thread. It
   * receives the execution's failure, or {@code null}, and returns the failure the stream reports,
   * for example with a cleanup failure attached. It must not wait for the stream's consumer.
   */
  @FunctionalInterface
  public interface ProductionEnd {
    RuntimeException productionEnded(RuntimeException failure);
  }

  private final TaskScheduler scheduler;

  public QueryProcessor(TaskScheduler scheduler) {
    if (scheduler == null) {
      throw new IllegalArgumentException("scheduler");
    }
    this.scheduler = scheduler;
  }

  /**
   * Runs {@code plan} once in {@code context}: every pipeline below the root on the calling thread,
   * then the root pipeline's workers on the scheduler. Returns once the root workers were
   * submitted; a failure before that is reported by the stream. Production holds one token of
   * {@code results} until it ended; result batches are reserved by it.
   */
  public ResultStream start(
      PhysicalPlan plan, ExecutionContext context, ResultHolder results, ProductionEnd onEnd) {
    return start(plan, context, results, ArrowResultFormat.INSTANCE, onEnd);
  }

  /**
   * Runs {@code plan} as {@link #start(PhysicalPlan, ExecutionContext, ResultHolder,
   * ProductionEnd)} does, with the root result collector writing {@code format}'s units.
   */
  public ResultStream start(
      PhysicalPlan plan,
      ExecutionContext context,
      ResultHolder results,
      ResultFormat format,
      ProductionEnd onEnd) {
    context.resultFormat(format);
    context.start(plan, results);
    // The snapshot acquisition that opened the execution's transaction validated the checkpoint
    // fingerprint once.
    context.profile().add(QueryProfile.Metric.FINGERPRINT_VALIDATIONS, plan.root().id(), 1);
    results.acquire();
    StreamingTask task = new StreamingTask(plan, context, scheduler, results, onEnd);
    ResultCollector root = (ResultCollector) plan.root();
    ResultStream stream = new ResultStream(task, root.names(), root.logicalTypes(), format.name());
    List<Pipeline> pipelines = plan.pipelines();
    try {
      if (context.isCancelled()) {
        throw QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, -1);
      }
      for (int i = 0; i < pipelines.size() - 1; i++) {
        new Task(plan, pipelines.get(i), context).run(scheduler);
      }
    } catch (RuntimeException | Error failure) {
      task.failBeforeStart(
          failure instanceof RuntimeException runtime
              ? runtime
              : new IllegalStateException(failure));
      return stream;
    }
    task.start();
    return stream;
  }
}
