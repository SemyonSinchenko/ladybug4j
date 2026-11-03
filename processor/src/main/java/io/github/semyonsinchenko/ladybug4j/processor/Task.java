package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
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
 * the source up, with one region-stage state in place of the operators of each region the
 * execution's {@link StageBindings} bind, runs the sink, combines, and closes its instances (sink
 * to source), its result set, and its {@code WORKER} scope in a {@code finally} block. The first
 * failure is kept and raises the cancellation flag. Failures of shared-state creation, job
 * submission, and finalize are wrapped with their operator and pipeline IDs like worker failures.
 * Workers that do not stop within one join timeout after cancellation are interrupted and
 * abandoned, and the execution fails with {@link ExecutionTimeoutException}, carrying any earlier
 * first error as suppressed. Happens-before comes from the futures' completion.
 *
 * <p>Each task emits one JFR pipeline-task event and each worker one task-worker event; the
 * worker's sources report their morsels through its {@link MorselTracker}.
 *
 * <p>Lifetime: one pipeline of one execution; worker jobs are {@code WORKER_LOCAL}.
 */
public final class Task {

  private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(Limits.TASK_POLL_MILLIS);
  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

  private final Pipeline pipeline;
  private final ExecutionContext context;
  private final PhysicalPlan plan;
  private boolean stopping;
  private long stopDeadline;
  private boolean interrupted;

  Task(PhysicalPlan plan, Pipeline pipeline, ExecutionContext context) {
    this.plan = plan;
    this.pipeline = pipeline;
    this.context = context;
  }

  /** A worker's profile counters and CPU time, merged by the coordinator after the join. */
  private record WorkerOutcome(OperatorProfile profile, long cpuNanos) {}

  void run(TaskScheduler scheduler) {
    context.pipelineStarting(pipeline.id());
    PipelineTaskEvent event = new PipelineTaskEvent();
    event.begin();
    context.governor().metrics().startHighWaterWindow();
    List<PhysicalOperator> byId = new ArrayList<>(pipeline.operators());
    byId.sort(Comparator.comparingInt(PhysicalOperator::id));
    for (PhysicalOperator operator : byId) {
      OperatorSharedState state;
      try {
        state = operator.createSharedState(context);
      } catch (RuntimeException | Error failure) {
        throw fail(failure, operator.id());
      }
      context.installSharedState(operator.id(), state);
    }
    int workers = pipeline.workerCount(context.options());
    boolean timed = new TaskWorkerEvent().isEnabled();
    long wallStart = System.nanoTime();
    List<Future<WorkerOutcome>> futures = new ArrayList<>(workers);
    for (int worker = 0; worker < workers; worker++) {
      int index = worker;
      long submitted = TaskWorkerEvent.submissionTime(timed);
      try {
        futures.add(scheduler.submit(() -> runWorker(index, submitted)));
      } catch (RejectedExecutionException rejected) {
        // The scheduler is closing, which cancels the execution; the jobs already submitted are
        // cancelled and awaited below.
        context.recordFailure(
            QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id()));
        break;
      }
    }
    long cpu = 0;
    ExecutionTimeoutException stuck = null;
    try {
      for (int i = 0; i < futures.size() && stuck == null; i++) {
        WorkerOutcome outcome;
        try {
          outcome = await(futures.get(i));
        } catch (ExecutionTimeoutException timeout) {
          // The remaining workers are abandoned, not waited for and never interrupted: an
          // interrupt must not reach a storage read. Queued ones never start; running ones stop at
          // their next cancellation check. The caller's scope closure reports their state, and
          // shared-arena buffers reject later accesses.
          for (int j = i; j < futures.size(); j++) {
            futures.get(j).cancel(false);
          }
          stuck = timeout;
          continue;
        }
        if (outcome != null) {
          context.profile().merge(outcome.profile());
          cpu += outcome.cpuNanos();
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
    context
        .profile()
        .recordPipeline(
            pipeline.id(),
            System.nanoTime() - wallStart,
            cpu,
            workers,
            context.governor().metrics().windowHighWaterBytes());
    event.end();
    if (event.shouldCommit()) {
      event.executionId = context.executionId();
      event.pipelineId = pipeline.id();
      event.workers = workers;
      event.cpuNanos = cpu;
      event.commit();
    }
    QueryExecutionException failure = context.firstError();
    if (stuck != null) {
      if (failure != null) {
        stuck.addSuppressed(failure);
      }
      throw stuck;
    }
    if (failure != null) {
      throw failure;
    }
    for (PhysicalOperator operator : pipeline.operators()) {
      try {
        context.sharedState(operator.id()).finalizeState();
      } catch (RuntimeException | Error finalizeFailure) {
        throw fail(finalizeFailure, operator.id());
      }
    }
  }

  /** Records a coordinator-side failure as the execution error, if it is the first one. */
  private QueryExecutionException fail(Throwable failure, int operatorId) {
    QueryExecutionException wrapped =
        failure instanceof QueryExecutionException execution
            ? execution
            : QueryExecutionException.failed(failure, operatorId, pipeline.id());
    context.recordFailure(wrapped);
    return wrapped;
  }

  /**
   * Waits for one worker: with the query deadline while the execution runs, and with the task's
   * single join window once it is cancelled, so the whole join after cancellation is bounded by one
   * join timeout. Never waits indefinitely.
   */
  private WorkerOutcome await(Future<WorkerOutcome> future) {
    while (true) {
      long now = System.nanoTime();
      long wait;
      if (context.isCancelled()) {
        if (!stopping) {
          stopping = true;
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
      } catch (CancellationException cancelledByScheduler) {
        context.recordFailure(
            QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id()));
        return null;
      } catch (ExecutionException escaped) {
        context.recordFailure(
            QueryExecutionException.failed(
                escaped.getCause(), QueryExecutionException.NO_OPERATOR, pipeline.id()));
        return null;
      } catch (InterruptedException interruptedWait) {
        // The interrupt becomes a cancellation; the flag is restored when the task returns, not
        // now, so the remaining waits inside the join window do not fail immediately and spin.
        interrupted = true;
        context.recordFailure(
            QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id()));
      }
    }
  }

  /** The region of {@code pipeline} whose first operator is {@code operatorId}. */
  static ExpressionStageRegion regionStartingAt(Pipeline pipeline, int operatorId) {
    for (ExpressionStageRegion region : pipeline.expressionStages()) {
      if (region.operatorIds().getFirst() == operatorId) {
        return region;
      }
    }
    throw new IllegalStateException(
        "operator " + operatorId + " is bound to a region stage but starts no region");
  }

  /** Runs worker {@code index}, whose job was submitted at {@code submitted}. */
  private WorkerOutcome runWorker(int index, long submitted) {
    long cpuStart = THREADS.getCurrentThreadCpuTime();
    TaskWorkerEvent event = new TaskWorkerEvent();
    boolean timed = event.isEnabled();
    long allocatedStart = timed ? THREADS.getCurrentThreadAllocatedBytes() : 0;
    long started = timed ? System.nanoTime() : 0;
    event.begin();
    WorkerContext worker = null;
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
            DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, context.governor(), scope);
        resultSet.addChunk(chunk);
        chunks.add(chunk);
        if (descriptor.singleState()) {
          chunk.setFlatSingleValue(0);
          chunk.setCount(1);
        }
      }
      worker = new WorkerContext(context, pipeline, index, scope, resultSet, chunks, profile);
      OperatorLocalState instance = null;
      StageBindings bindings = context.stageBindings();
      int boundUntil = -1;
      List<PhysicalOperator> operators = pipeline.operators();
      for (int i = 0; i < operators.size(); i++) {
        PhysicalOperator operator = operators.get(i);
        creating = operator.id();
        if (i <= boundUntil) {
          continue;
        }
        RegionStage stage = bindings.stageAt(operator.id());
        if (stage != null) {
          boundUntil = i + regionStartingAt(pipeline, operator.id()).operatorIds().size() - 1;
          instance = stage.createLocalState(worker, instance);
        } else {
          instance = operator.createLocalState(worker, instance);
        }
        instances.add(instance);
      }
      creating = pipeline.sink().id();
      Sink sink = (Sink) instance;
      sink.execute();
      sink.combine();
      worker.morsels().workerFinished();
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
    event.end();
    if (event.shouldCommit()) {
      event.executionId = context.executionId();
      event.pipelineId = pipeline.id();
      event.workerIndex = index;
      if (timed) {
        long ended = System.nanoTime();
        long firstClaim = worker == null ? ended : worker.morsels().firstClaimNanos(ended);
        event.queuedNanos = TaskWorkerEvent.queuedSince(submitted, started);
        event.setupNanos = firstClaim - started;
      }
      event.morsels =
          profile.get(QueryProfile.Metric.MORSELS, pipeline.operators().getFirst().id());
      event.allocatedBytes = THREADS.getCurrentThreadAllocatedBytes() - allocatedStart;
      event.commit();
    }
    return new WorkerOutcome(profile, THREADS.getCurrentThreadCpuTime() - cpuStart);
  }
}
