package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.storage.SystemConfig;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The execution of one pipeline: native {@code ProcessorTask} with the waiting part of {@code
 * TaskScheduler::scheduleTaskAndWaitOrError}. It creates the pipeline operators' shared states in
 * operator-ID order, submits {@code min(maxThreads, source parallelism)} worker jobs together,
 * waits for every one with the query deadline, and, only when no worker failed, finalizes the
 * pipeline's shared states once from the source to the sink.
 *
 * <p>Each worker builds its result set from the pipeline descriptor and its operator instances from
 * the source up, runs the sink, combines, and closes its instances (sink to source), its result
 * set, and its {@code WORKER} scope in a {@code finally} block. The first failure is kept and
 * raises the cancellation flag; a worker that does not stop within the join timeout after
 * cancellation fails the execution with {@link ExecutionTimeoutException} instead of being waited
 * for. Happens-before comes from the futures' completion.
 *
 * <p>Lifetime: one pipeline of one execution; worker jobs are {@code WORKER_LOCAL}.
 */
public final class Task {

  private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
  private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

  private final Pipeline pipeline;
  private final ExecutionContext context;
  private final PhysicalPlan plan;

  Task(PhysicalPlan plan, Pipeline pipeline, ExecutionContext context) {
    this.plan = plan;
    this.pipeline = pipeline;
    this.context = context;
  }

  /** A worker's profile counters and CPU time, merged by the coordinator after the join. */
  private record WorkerOutcome(OperatorProfile profile, long cpuNanos) {}

  void run(TaskScheduler scheduler) {
    List<PhysicalOperator> byId = new ArrayList<>(pipeline.operators());
    byId.sort(Comparator.comparingInt(PhysicalOperator::id));
    for (PhysicalOperator operator : byId) {
      context.installSharedState(operator.id(), operator.createSharedState(context));
    }
    int workers = pipeline.workerCount(context.options().maxThreads());
    long wallStart = System.nanoTime();
    List<Future<WorkerOutcome>> futures = new ArrayList<>(workers);
    for (int worker = 0; worker < workers; worker++) {
      int index = worker;
      futures.add(scheduler.submit(() -> runWorker(index)));
    }
    long cpu = 0;
    for (Future<WorkerOutcome> future : futures) {
      WorkerOutcome outcome = await(future);
      if (outcome != null) {
        context.profile().merge(outcome.profile());
        cpu += outcome.cpuNanos();
      }
    }
    context
        .profile()
        .recordPipeline(
            pipeline.id(),
            System.nanoTime() - wallStart,
            cpu,
            workers,
            context.governor().metrics().highWaterBytes());
    QueryExecutionException failure = context.firstError();
    if (failure != null) {
      throw failure;
    }
    for (PhysicalOperator operator : pipeline.operators()) {
      context.sharedState(operator.id()).finalizeState();
    }
  }

  /**
   * Waits for one worker: with the query deadline while the execution runs, and with the join
   * timeout once it is cancelled. Never waits indefinitely.
   */
  private WorkerOutcome await(Future<WorkerOutcome> future) {
    long stopDeadline = Long.MAX_VALUE;
    while (true) {
      long now = System.nanoTime();
      long wait;
      if (context.isCancelled()) {
        if (stopDeadline == Long.MAX_VALUE) {
          stopDeadline = now + context.options().joinTimeout().toNanos();
        }
        wait = stopDeadline - now;
        if (wait <= 0) {
          throw new ExecutionTimeoutException(
              "stopping the workers after cancellation",
              context.options().joinTimeout(),
              pipeline.id());
        }
      } else {
        long remaining = context.remainingNanos();
        if (remaining <= 0) {
          context.recordFailure(
              new ExecutionTimeoutException(
                  "the query deadline", context.options().queryTimeout(), pipeline.id()));
          continue;
        }
        wait = Math.min(remaining, POLL_NANOS);
      }
      try {
        return future.get(wait, TimeUnit.NANOSECONDS);
      } catch (TimeoutException stillRunning) {
        // Re-evaluate the cancellation state and deadlines.
      } catch (ExecutionException escaped) {
        context.recordFailure(
            QueryExecutionException.failed(
                escaped.getCause(), QueryExecutionException.NO_OPERATOR, pipeline.id()));
        return null;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        context.recordFailure(
            QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id()));
      }
    }
  }

  private WorkerOutcome runWorker(int index) {
    long cpuStart = THREADS.getCurrentThreadCpuTime();
    OperatorProfile profile = new OperatorProfile(plan.operatorCount());
    MemoryScope scope = null;
    ResultSet resultSet = null;
    List<OperatorLocalState> instances = new ArrayList<>();
    int creating = QueryExecutionException.NO_OPERATOR;
    try {
      scope =
          context
              .queryScope()
              .createChild("pipeline-" + pipeline.id() + "-worker-" + index, ScopeRole.WORKER);
      resultSet = ResultSet.create();
      List<DataChunk> chunks = new ArrayList<>();
      for (ResultSetDescriptor.ChunkDescriptor descriptor : pipeline.descriptor().chunks()) {
        if (descriptor.operatorOwned()) {
          continue;
        }
        DataChunk chunk =
            DataChunk.create(SystemConfig.DEFAULT_VECTOR_CAPACITY, context.governor(), scope);
        resultSet.addChunk(chunk);
        chunks.add(chunk);
        if (descriptor.singleState()) {
          chunk.setFlatSingleValue(0);
          chunk.setCount(1);
        }
      }
      WorkerContext worker =
          new WorkerContext(context, pipeline, index, scope, resultSet, chunks, profile);
      OperatorLocalState instance = null;
      for (PhysicalOperator operator : pipeline.operators()) {
        creating = operator.id();
        instance = operator.createLocalState(worker, instance);
        instances.add(instance);
      }
      creating = pipeline.sink().id();
      Sink sink = (Sink) instance;
      sink.execute();
      sink.combine();
    } catch (QueryExecutionException failure) {
      context.recordFailure(failure);
    } catch (RuntimeException | Error failure) {
      context.recordFailure(QueryExecutionException.failed(failure, creating, pipeline.id()));
    } finally {
      RuntimeException cleanup = null;
      for (int i = instances.size() - 1; i >= 0; i--) {
        cleanup = Cleanup.close(instances.get(i), cleanup);
      }
      cleanup = Cleanup.close(resultSet, cleanup);
      cleanup = Cleanup.close(scope, cleanup);
      if (cleanup != null) {
        context.recordFailure(
            QueryExecutionException.failed(
                cleanup, QueryExecutionException.NO_OPERATOR, pipeline.id()));
      }
    }
    return new WorkerOutcome(profile, THREADS.getCurrentThreadCpuTime() - cpuStart);
  }
}
