package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/**
 * The execution of one pipeline: native {@code ProcessorTask} with the waiting part of {@code
 * TaskScheduler::scheduleTaskAndWaitOrError}. It creates the pipeline operators' shared states in
 * operator-ID order, submits {@code min(maxThreads, source parallelism, ceil(morsels / M))} worker
 * jobs together (the morsel term only for a source that reports its exact morsel count), waits for
 * every one with the query deadline, and, only when no worker failed, finalizes the pipeline's
 * shared states once from the source to the sink. A pipeline of one worker runs it on the
 * coordinating thread instead, with no job and no wait, unless that thread is a scheduler thread;
 * its cancellation checks then watch the deadline and the coordinator's interrupt (change 124.13).
 *
 * <p>Each worker builds its result set from the pipeline descriptor and its operator instances from
 * the source up, with one region-stage state in place of the operators of each region the
 * execution's {@link StageBindings} bind, runs the sink, combines, and closes its instances (sink
 * to source), its result set, and its {@code WORKER} scope in a {@code finally} block. The first
 * failure is kept and raises the cancellation flag. Failures of shared-state creation, job
 * submission, and finalize are wrapped with their operator and pipeline IDs like worker failures.
 * Workers that do not stop within one join timeout after cancellation are abandoned without an
 * interrupt, and the execution fails with its first error, carrying the {@link
 * ExecutionTimeoutException} of the join as suppressed. Happens-before comes from the futures'
 * completion.
 *
 * <p>A spilled hash join probed in this pipeline plans its passes before the pipeline's shared
 * states are created (change 140, design D4). With more than one pass, the workers run once per
 * pass: worker {@code w} of pass {@code k} has index {@code k * maxThreads + w}, the source gets a
 * fresh shared state per pass while every other shared state stays, and the next pass loads after
 * every worker of the previous one ended. A failure or an early completion ends the passes;
 * finalize runs once, after the last pass.
 *
 * <p>Each task emits one JFR pipeline-task event and each worker one task-worker event; the
 * worker's sources report their morsels through its {@link MorselTracker}.
 *
 * <p>Lifetime: one pipeline of one execution; worker jobs are {@code WORKER_LOCAL}.
 */
public final class Task {

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

  private final Pipeline pipeline;
  private final ExecutionContext context;
  private final PhysicalPlan plan;
  // Change 140: the table of the spilled join whose passes this task runs; null with one pass.
  private HashTable passDriver;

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
    boolean iterativeSink = pipeline.sink() instanceof IterativeSink;
    int passes = planJoinPasses(iterativeSink);
    int maxThreads = context.options().maxThreads();
    List<PhysicalOperator> byId = new ArrayList<>(pipeline.operators());
    byId.sort(Comparator.comparingInt(PhysicalOperator::id));
    context.workerSlots(passes > 1 ? maxThreads * passes : 0);
    try {
      for (PhysicalOperator operator : byId) {
        OperatorSharedState state;
        try {
          state = operator.createSharedState(context);
        } catch (RuntimeException | Error failure) {
          throw fail(failure, operator.id());
        }
        context.installSharedState(operator.id(), state);
      }
    } finally {
      context.workerSlots(0);
    }
    int workers = pipeline.workerCount(context.options(), pipeline.source().exactWork(context));
    startSpillableSink(workers);
    // Change 124.13, design D1: one worker runs on the coordinator itself, unless the coordinator
    // is a scheduler thread, which must not hold its thread for a whole pipeline.
    boolean inline =
        workers == 1 && !iterativeSink && !scheduler.isWorkerThread(Thread.currentThread());
    boolean timed = new TaskWorkerEvent().isEnabled();
    long wallStart = System.nanoTime();
    BoundedJobJoin join = new BoundedJobJoin(context, pipeline);
    List<Future<WorkerOutcome>> futures = new ArrayList<>(workers);
    long cpu = 0;
    ExecutionTimeoutException stuck = null;
    if (pipeline.sink() instanceof IterativeSink iterative) {
      LevelRunner runner = null;
      try {
        runner = new LevelRunner(plan, pipeline, context, scheduler);
        try (LevelRunner active = runner) {
          iterative.iterate(active);
        }
      } catch (ExecutionTimeoutException timeout) {
        stuck = timeout;
      } catch (RuntimeException | Error failure) {
        fail(failure, iterative.id());
      } finally {
        if (runner != null) cpu = runner.cpuNanos();
      }
    }
    try {
      for (int pass = 0; pass < passes && stuck == null; pass++) {
        if (pass > 0) {
          // Every worker of the previous pass ended; a failure or an early completion ends the
          // passes (design D4 of change 140).
          if (context.firstError() != null
              || context.completion(pipeline.id()).completedThrough() >= 0
              || !endPass(pass - 1)
              || !startPass(pass)) {
            break;
          }
          // The sink's minimum was reserved for the first pass; the runs of earlier passes'
          // consumers spill when a later pass's reservation is denied.
          workers = pipeline.workerCount(context.options(), pipeline.source().exactWork(context));
          inline = workers == 1 && !scheduler.isWorkerThread(Thread.currentThread());
          futures.clear();
        }
        int base = pass * maxThreads;
        if (inline) {
          WorkerOutcome outcome = runWorker(base, TaskWorkerEvent.submissionTime(timed), join);
          context.profile().merge(outcome.profile());
          cpu += outcome.cpuNanos();
        }
        for (int worker = 0; !iterativeSink && !inline && worker < workers; worker++) {
          int index = base + worker;
          long submitted = TaskWorkerEvent.submissionTime(timed);
          try {
            futures.add(scheduler.submit(() -> runWorker(index, submitted, null)));
          } catch (RejectedExecutionException rejected) {
            // The scheduler is closing, which cancels the execution; the jobs already submitted
            // are cancelled and awaited below.
            context.recordFailure(
                QueryExecutionException.cancelled(
                    QueryExecutionException.NO_OPERATOR, pipeline.id()));
            break;
          }
        }
        for (int i = 0; i < futures.size() && stuck == null; i++) {
          WorkerOutcome outcome;
          try {
            outcome = join.await(futures.get(i));
          } catch (ExecutionTimeoutException timeout) {
            // The remaining workers are abandoned, not waited for and never interrupted: an
            // interrupt must not reach a storage read. Queued ones never start; running ones stop
            // at their next cancellation check. The caller's scope closure reports their state,
            // and shared-arena buffers reject later accesses.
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
      }
    } catch (RuntimeException | Error failure) {
      // A pass that failed to load: the first error ends the execution below.
      fail(failure, QueryExecutionException.NO_OPERATOR);
    } finally {
      join.close();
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
      // A join times out only after cancellation, which records the first error before the flag
      // rises; that error stays the execution's error and carries the timeout.
      if (failure == null) {
        throw stuck;
      }
      failure.addSuppressed(stuck);
      throw failure;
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
    RuntimeException closeFailure = context.closeSharedStatesEndingAt(pipeline.id(), null);
    if (closeFailure != null) {
      throw fail(closeFailure, QueryExecutionException.NO_OPERATOR);
    }
  }

  /**
   * Plans the probe passes of every spilled join probed in this pipeline, before its shared states
   * exist (change 140, design D4): the first probe over a repeatable source, with no {@code LIMIT}
   * or {@code SKIP} below it, may drive passes; every other one loads its whole table. Returns the
   * number of passes.
   */
  private int planJoinPasses(boolean iterativeSink) {
    boolean repeatable = !iterativeSink && pipeline.source().repeatableSource();
    int sinkWorkers =
        pipeline.sink().spillable() && context.memoryPlan() != null
            ? context.options().maxThreads()
            : 0;
    boolean limited = false;
    int passes = 1;
    for (PhysicalOperator operator : pipeline.operators()) {
      if (operator instanceof Limit || operator instanceof Skip) {
        limited = true;
      }
      if (!(operator instanceof HashJoinProbe probe)) {
        // An intersect or path-property probe never drives passes (change 141, design D5).
        loadWhole(operator, sinkWorkers);
        continue;
      }
      HashTable table = (HashTable) context.sharedState(probe.build().id());
      if (!table.awaitsProbePlan()) {
        continue;
      }
      boolean drive = passDriver == null && repeatable && !limited;
      int count;
      try {
        count = table.planProbe(pipeline.id(), drive, sinkWorkers);
      } catch (RuntimeException | Error failure) {
        throw fail(failure, probe.id());
      }
      if (count > 1) {
        passDriver = table;
        passes = count;
      }
    }
    return passes;
  }

  /** Loads the whole table of each spilled build {@code operator} reads, other than a join's. */
  private void loadWhole(PhysicalOperator operator, int sinkWorkers) {
    for (HashJoinBuild build : wholeLoadedBuilds(operator)) {
      HashTable table = (HashTable) context.sharedState(build.id());
      if (!table.awaitsProbePlan()) {
        continue;
      }
      try {
        table.planProbe(pipeline.id(), false, sinkWorkers);
      } catch (RuntimeException | Error failure) {
        throw fail(failure, operator.id());
      }
    }
  }

  /**
   * The builds an intersect or a path-property probe reads: spilled join tables those operators
   * read back whole, as they run no probe passes; none for any other operator.
   */
  static List<HashJoinBuild> wholeLoadedBuilds(PhysicalOperator operator) {
    return switch (operator) {
      case Intersect intersect -> intersect.builds();
      case PathPropertyProbe probe -> probe.builds();
      default -> List.of();
    };
  }

  /** Waits for the minimum of a spillable sink's consumers before a pass's workers start. */
  private void startSpillableSink(int workers) {
    if (pipeline.sink().spillable() && context.memoryPlan() != null) {
      try {
        context.memoryPlan().pipelineStarting(workers);
      } catch (RuntimeException | Error failure) {
        throw fail(failure, pipeline.sink().id());
      }
    }
  }

  /**
   * Ends pass {@code pass} for the sink's shared state; returns false, with the failure recorded,
   * when that fails.
   */
  private boolean endPass(int pass) {
    try {
      context.sharedState(pipeline.sink().id()).passEnded();
      return true;
    } catch (RuntimeException | Error failure) {
      fail(failure, pipeline.sink().id());
      return false;
    }
  }

  /**
   * Starts pass {@code pass}: the source gets a fresh shared state and the driving join loads the
   * pass's partitions. Returns false, with the failure recorded, when either fails.
   */
  private boolean startPass(int pass) {
    PhysicalOperator source = pipeline.source();
    try {
      OperatorSharedState previous = context.sharedState(source.id());
      context.installSharedState(source.id(), source.createSharedState(context));
      RuntimeException closeFailure = Cleanup.close(previous, null);
      if (closeFailure != null) {
        throw closeFailure;
      }
      passDriver.loadProbePass(pass);
      return true;
    } catch (RuntimeException | Error failure) {
      fail(failure, source.id());
      return false;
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

  /**
   * Runs worker {@code index}, whose job was submitted at {@code submitted}; {@code inline} is the
   * join of a coordinator that runs the worker itself, or {@code null} on a scheduler thread.
   */
  private WorkerOutcome runWorker(int index, long submitted, BoundedJobJoin inline) {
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
            DataChunk.create(
                pipeline.vectorCapacity(context.vectorCapacity()), context.governor(), scope);
        resultSet.addChunk(chunk);
        chunks.add(chunk);
        if (descriptor.singleState()) {
          chunk.setFlatSingleValue(0);
          chunk.setCount(1);
        }
      }
      worker = new WorkerContext(context, pipeline, index, scope, resultSet, chunks, profile);
      if (inline != null) {
        worker.runInline(inline);
      }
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
      if (instance instanceof Sink sink) {
        sink.execute();
        sink.combine();
      } else {
        // A pipeline may end at a terminal streaming operator, as the node-predicate child's
        // semi masker does: drain it so it consumes and masks every input batch.
        while (instance.getNextTuple()) {
          // The terminal operator consumed the batch.
        }
      }
      worker.morsels().workerFinished();
    } catch (QueryExecutionException failure) {
      context.recordFailure(failure);
    } catch (RuntimeException | Error failure) {
      if (inline != null) {
        // A page read that saw the coordinator's interrupt before the next check: a cancellation.
        inline.checkInline();
      }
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
