package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.processor.join.ProbePasses;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHandOff;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import io.github.semyonsinchenko.ladybug4j.processor.result.RetainedChunks;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;

/**
 * The execution of the root pipeline of a streamed result. Unlike {@link Task} it has no waiting
 * coordinator: the caller creates the root operators' shared states and submits the workers, each
 * worker publishes result batches through the {@link ResultHandOff}, and the coordination duties
 * move to whichever thread observes the event.
 *
 * <ul>
 *   <li>A worker whose batch does not fit parks: its job returns and its operator states, result
 *       set, current morsel, and held batch stay in its {@link Worker}. The consumer that takes a
 *       batch resubmits one parked worker, whose next job first publishes the held batch.
 *       Resubmission through the scheduler's queue orders the two jobs.
 *   <li>The thread that sees no worker running, and none parked or the stream failed, ends
 *       production exactly once: it closes parked workers' states, merges the profile, finalizes
 *       the root pipeline and validates the database file's checkpoint fingerprint after a success,
 *       closes every shared state of the plan in reverse operator-ID order, runs the {@link
 *       QueryProcessor.ProductionEnd} callback, and marks the hand-off done. A cancellation that
 *       finds no worker running ends production on the cancelling thread.
 * </ul>
 *
 * <p>A spilled join probed here may drive probe passes ({@link ProbePasses}) as in a {@link Task}:
 * the thread that ends a pass, instead of ending production, ends the pass at the sink, loads the
 * next one and submits its workers, and the stream stays open in between. A failure, cancellation,
 * early completion or consumer close ends production at the next pass boundary.
 *
 * <p>Each run segment of a worker, from submission to park or finish, emits one JFR task-worker
 * event and adds its CPU time to the worker; only the segment that builds the worker's state has a
 * setup time. The pipeline's profile is complete once production ended.
 *
 * <p>Lifetime: the root pipeline of one execution; worker jobs are {@code WORKER_LOCAL}.
 */
public final class StreamingTask {

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

  private final PhysicalPlan plan;
  private final Pipeline pipeline;
  private final ExecutionContext context;
  private final TaskScheduler scheduler;
  private final ResultHandOff<Worker> handOff;
  private final ResultHolder results;
  private final QueryProcessor.ProductionEnd listener;
  private final List<Runnable> endedCallbacks = new ArrayList<>();
  private final List<Worker> workers = new ArrayList<>();
  private ProbePasses probePasses;
  // The probe pass running; written only by the thread that starts a pass, after every worker of
  // the previous pass finished, which the hand-off's lock orders.
  private int pass;
  private boolean callbacksRan;
  private volatile boolean ended;
  private volatile boolean succeeded;
  // A test seam run between the consumer seeing the end of the stream and production done.
  private volatile Runnable beforeProductionDone;
  private final PipelineTaskEvent event = PlatformSupport.JFR ? new PipelineTaskEvent() : null;
  private long wallStart;
  private boolean timed;

  StreamingTask(
      PhysicalPlan plan,
      ExecutionContext context,
      TaskScheduler scheduler,
      ResultHolder results,
      QueryProcessor.ProductionEnd listener) {
    this.plan = plan;
    this.pipeline = plan.pipelines().getLast();
    this.context = context;
    this.scheduler = scheduler;
    this.results = results;
    this.listener = listener;
    this.handOff = new ResultHandOff<>(pipeline.workerCount(context.options()));
    context.streamInto(handOff);
  }

  public ResultHandOff<Worker> handOff() {
    return handOff;
  }

  public Pipeline pipeline() {
    return pipeline;
  }

  public ExecutionContext context() {
    return context;
  }

  PhysicalPlan plan() {
    return plan;
  }

  /**
   * Ends production before the root pipeline started, after a dependency pipeline failed or the
   * execution was cancelled.
   */
  void failBeforeStart(RuntimeException failure) {
    QueryExecutionException wrapped =
        failure instanceof QueryExecutionException execution
            ? execution
            : QueryExecutionException.failed(
                failure, QueryExecutionException.NO_OPERATOR, pipeline.id());
    context.recordFailure(wrapped);
    if (handOff.fail(context.firstError())) {
      endProduction();
    }
  }

  /**
   * Creates the root operators' shared states in operator-ID order and submits the workers. Any
   * failure is recorded and ends production; it never throws.
   */
  void start() {
    context.pipelineStarting(pipeline.id());
    if (event != null) {
      event.begin();
    }
    wallStart = System.nanoTime();
    context.governor().metrics().startHighWaterWindow();
    int count = pipeline.workerCount(context.options());
    timed = (PlatformSupport.JFR && new TaskWorkerEvent().isEnabled());
    handOff.workersStarting(count);
    context.installCancelHook(this::cancelled);
    List<PhysicalOperator> byId = new ArrayList<>(pipeline.operators());
    byId.sort(Comparator.comparingInt(PhysicalOperator::id));
    try {
      // The root sink does not spill, so the room keeps no consumer minimum for it.
      probePasses = ProbePasses.plan(pipeline, context, pipeline.source().repeatableSource(), 0);
      int passes = probePasses.passes();
      context.workerSlots(passes > 1 ? context.options().maxThreads() * passes : 0);
      try {
        for (PhysicalOperator operator : byId) {
          OperatorSharedState state;
          try {
            state = operator.createSharedState(context);
          } catch (RuntimeException | Error failure) {
            throw QueryExecutionException.failed(failure, operator.id(), pipeline.id());
          }
          context.installSharedState(operator.id(), state);
        }
      } finally {
        context.workerSlots(0);
      }
    } catch (QueryExecutionException failure) {
      context.recordFailure(failure);
      for (int i = 0; i < count; i++) {
        if (handOff.workerFinished()) {
          passFinished();
        }
      }
      return;
    }
    // The source's exact morsel count may lower the bound counted above.
    int started =
        pipeline.splitSourceMorsels(
            context, pipeline.workerCount(context.options(), pipeline.source().exactWork(context)));
    handOff.fewerWorkers(count - started);
    submitWorkers(started);
    if (context.isCancelled()) {
      cancelled();
    }
  }

  /**
   * Creates and submits the {@code count} workers of the current pass, which the hand-off already
   * counts as running; worker {@code w} of pass {@code k} has index {@code k × maxThreads + w}.
   */
  private void submitWorkers(int count) {
    int base = pass * context.options().maxThreads();
    List<Worker> started = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      Worker worker = new Worker(base + index);
      workers.add(worker);
      started.add(worker);
    }
    for (int index = 0; index < count; index++) {
      try {
        scheduler.execute(new Segment(started.get(index), QueueTiming.submissionTime(timed)));
      } catch (RejectedExecutionException rejected) {
        // The scheduler is closing, which cancels the execution: this worker and every later one
        // never start.
        context.recordFailure(
            QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id()));
        for (int rest = index; rest < count; rest++) {
          if (handOff.workerFinished()) {
            passFinished();
          }
        }
        return;
      }
    }
  }

  /**
   * The last worker of a pass finished and this thread claimed the end: starts the next probe pass
   * unless the passes are done, the execution failed or was cancelled, or an operator completed the
   * pipeline early; otherwise ends production.
   */
  private void passFinished() {
    if (probePasses != null
        && pass + 1 < probePasses.passes()
        && context.firstError() == null
        && !context.isCancelled()
        && context.completion(pipeline.id()).completedThrough() < 0
        && startNextPass()) {
      return;
    }
    endProduction();
  }

  /**
   * Ends the current pass at the sink, loads the next one and submits its workers. Returns false,
   * with any failure recorded and the end still claimed, when production must end instead.
   */
  private boolean startNextPass() {
    try {
      probePasses.endPass(pipeline, context);
      pass++;
      probePasses.startPass(pipeline, context, pass);
    } catch (QueryExecutionException failure) {
      context.recordFailure(failure);
      return false;
    }
    int count =
        pipeline.splitSourceMorsels(
            context, pipeline.workerCount(context.options(), pipeline.source().exactWork(context)));
    if (!handOff.nextPass(count)) {
      return false;
    }
    submitWorkers(count);
    return true;
  }

  /** The execution's cancellation hook: fails the stream and ends production if no worker runs. */
  private void cancelled() {
    QueryExecutionException failure = context.firstError();
    if (failure == null) {
      failure =
          QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id());
    }
    if (handOff.fail(failure)) {
      endProduction();
    }
  }

  /** Resubmits {@code worker}, taken from the parked ones by a consumer. */
  public void resume(Worker worker) {
    try {
      scheduler.execute(new Segment(worker, QueueTiming.submissionTime(timed)));
    } catch (RejectedExecutionException rejected) {
      context.recordFailure(
          QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id()));
      worker.closeState();
      if (handOff.resumeFailed()) {
        passFinished();
      }
    }
  }

  /**
   * Runs {@code callback} once production ended, after its profile is complete and before the
   * hand-off reports production done, or at once if it already ended.
   */
  public void whenProductionEnded(Runnable callback) {
    synchronized (endedCallbacks) {
      if (!callbacksRan) {
        endedCallbacks.add(callback);
        return;
      }
    }
    callback.run();
  }

  /**
   * Runs {@code hook} on the thread ending production after the stream's end or failure became
   * visible to the consumer and before production is done; a test seam for this package.
   */
  public void beforeProductionDone(Runnable hook) {
    beforeProductionDone = hook;
  }

  /** Whether production ended, so its profile is complete. */
  public boolean ended() {
    return ended;
  }

  /** Whether production ended after publishing every batch. */
  public boolean succeeded() {
    return succeeded;
  }

  /** Ends production; runs once, on the thread that claimed it from the hand-off. */
  private void endProduction() {
    RuntimeException failure = context.firstError();
    for (Worker parked : handOff.drainParked()) {
      failure = attach(failure, parked.closeState());
    }
    long cpu = 0;
    for (Worker worker : workers) {
      if (worker.profile != null) {
        context.profile().merge(worker.profile);
      }
      cpu += worker.cpuNanos;
    }
    context.applyLiveRegions();
    if (!workers.isEmpty()) {
      context
          .profile()
          .recordPipeline(
              pipeline.id(),
              System.nanoTime() - wallStart,
              cpu,
              workers.size(),
              context.governor().metrics().windowHighWaterBytes());
      if (event != null) {
        event.end();
      }
      if (event != null && event.shouldCommit()) {
        event.executionId = context.executionId();
        event.pipelineId = pipeline.id();
        event.workers = workers.size();
        event.cpuNanos = cpu;
        event.commit();
      }
    }
    if (failure == null && !workers.isEmpty()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        try {
          context.sharedState(operator.id()).finalizeState();
        } catch (RuntimeException | Error finalizeFailure) {
          failure = QueryExecutionException.failed(finalizeFailure, operator.id(), pipeline.id());
          break;
        }
      }
    }
    failure = context.closeOpenSharedStates(failure);
    try {
      failure = listener.productionEnded(failure);
    } catch (RuntimeException | Error listenerFailure) {
      failure = Cleanup.attach(failure, listenerFailure);
    }
    // Production lets go of the result's memory before its end becomes visible, so a consumer that
    // read the end gets every byte back on its own last release.
    try {
      results.release();
    } catch (RuntimeException | Error releaseFailure) {
      failure = Cleanup.attach(failure, releaseFailure);
    }
    failure = handOff.decide(failure);
    succeeded = failure == null;
    ended = true;
    List<Runnable> callbacks;
    synchronized (endedCallbacks) {
      callbacksRan = true;
      callbacks = List.copyOf(endedCallbacks);
      endedCallbacks.clear();
    }
    for (Runnable callback : callbacks) {
      try {
        callback.run();
      } catch (RuntimeException callbackFailure) {
        // Callbacks must not throw; a failing one never stops production's end.
      }
    }
    try {
      ResultHandOff.closeAll(handOff.endProduction(failure));
    } catch (RuntimeException discardFailure) {
      // A failed or closed stream's discarded batches; their bytes are released on every path.
    } finally {
      Runnable hook = beforeProductionDone;
      if (hook != null) {
        hook.run();
      }
      handOff.markProductionDone();
    }
  }

  private static RuntimeException attach(RuntimeException primary, RuntimeException next) {
    return next == null ? primary : Cleanup.attach(primary, next);
  }

  /** One run segment of a worker: from its submission until it parks or finishes. */
  private final class Segment extends FutureTask<Void> {

    private final Worker worker;

    Segment(Worker worker, long submitted) {
      super(() -> worker.runSegment(submitted), null);
      this.worker = worker;
    }

    /** A segment cancelled before it ran was dropped by a closing scheduler: the worker stops. */
    @Override
    protected void done() {
      if (isCancelled()) {
        context.recordFailure(
            QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id()));
        worker.closeState();
        if (handOff.workerFinished()) {
          passFinished();
        }
      }
    }
  }

  /**
   * One root worker and every piece of state it keeps between run segments. Only the thread that
   * runs its current segment, or the thread ending production after it parked or stopped, touches
   * it; the hand-off's lock and the scheduler's queue order those threads.
   */
  public final class Worker {

    private final int index;
    private OperatorProfile profile;
    private MemoryScope scope;
    private ResultSet resultSet;
    private final List<OperatorLocalState> instances = new ArrayList<>();
    private ResultCollector.RootSink sink;
    private WorkerContext workerContext;
    // The worker's statement-retained chunk set, or null.
    private RetainedChunks.WorkerChunks retained;
    private long cpuNanos;
    private boolean closed;

    Worker(int index) {
      this.index = index;
    }

    /**
     * Runs until the worker parks or stops, for the segment submitted at {@code submitted}; never
     * throws.
     */
    void runSegment(long submitted) {
      while (true) {
        long cpuStart = THREADS.getCurrentThreadCpuTime();
        TaskWorkerEvent segmentEvent = PlatformSupport.JFR ? new TaskWorkerEvent() : null;
        boolean timed = segmentEvent != null && segmentEvent.isEnabled();
        long allocatedStart = timed ? THREADS.getCurrentThreadAllocatedBytes() : 0;
        long started = timed ? System.nanoTime() : 0;
        if (segmentEvent != null) {
          segmentEvent.begin();
        }
        boolean parkRequested = false;
        boolean builds = sink == null;
        int creating = QueryExecutionException.NO_OPERATOR;
        try {
          if (builds) {
            creating = create();
          }
          creating = pipeline.sink().id();
          parkRequested = !sink.run();
          if (!parkRequested) {
            workerContext.morsels().workerFinished();
          }
        } catch (QueryExecutionException failure) {
          context.recordFailure(failure);
        } catch (RuntimeException | Error failure) {
          context.recordFailure(QueryExecutionException.failed(failure, creating, pipeline.id()));
        }
        endSegment(segmentEvent, cpuStart, allocatedStart, timed, submitted, started, builds);
        // A retry runs at once, without a queue wait.
        submitted = QueueTiming.UNTIMED;
        if (parkRequested) {
          switch (handOff.park(this)) {
            case PARKED -> {
              return;
            }
            case RETRY -> {
              continue;
            }
            case STOP -> {}
          }
        }
        RuntimeException cleanup = closeState();
        if (cleanup != null) {
          context.recordFailure(
              QueryExecutionException.failed(
                  cleanup, QueryExecutionException.NO_OPERATOR, pipeline.id()));
        }
        if (handOff.workerFinished()) {
          passFinished();
        }
        return;
      }
    }

    /**
     * The worker's chunk set from the statement's cache, or null when the execution allocates per
     * execution.
     */
    private RetainedChunks.WorkerChunks retainedSet() {
      RetainedChunks cache = context.retainedChunks();
      // Retained sets are per worker index, which probe passes do not reuse.
      if (cache == null || probePasses.passes() > 1) {
        return null;
      }
      int resultChunks = 0;
      for (ResultSetDescriptor.ChunkDescriptor descriptor : pipeline.descriptor().chunks()) {
        resultChunks += descriptor.operatorOwned() ? 0 : 1;
      }
      return cache.take(pipeline.id(), index, resultChunks);
    }

    /** A new result-set chunk of the retained set, or one of the execution after a denial. */
    private DataChunk retainedResultChunk() {
      try {
        return DataChunk.create(
            pipeline.vectorCapacity(context.vectorCapacity()), retained.governor, retained.scope);
      } catch (MemoryLimitExceededException denied) {
        // The set then holds execution memory and is not retained.
        return DataChunk.create(
            pipeline.vectorCapacity(context.vectorCapacity()), context.governor(), scope);
      }
    }

    /** Builds the worker's scope, result set, and operator instances; returns the last ID built. */
    private int create() {
      profile = new OperatorProfile(plan.operatorCount());
      scope =
          context
              .queryScope()
              .createChild("pipeline-" + pipeline.id() + "-worker-" + index, ScopeRole.WORKER);
      resultSet = ResultSet.create();
      retained = retainedSet();
      List<DataChunk> chunks = new ArrayList<>();
      int resultChunk = 0;
      for (ResultSetDescriptor.ChunkDescriptor descriptor : pipeline.descriptor().chunks()) {
        if (descriptor.operatorOwned()) {
          continue;
        }
        DataChunk chunk;
        if (retained != null && retained.reused) {
          chunk = retained.resultChunks.get(resultChunk);
        } else if (retained != null) {
          chunk = retainedResultChunk();
          retained.resultChunks.add(chunk);
        } else {
          chunk =
              DataChunk.create(
                  pipeline.vectorCapacity(context.vectorCapacity()), context.governor(), scope);
        }
        resultChunk++;
        resultSet.addChunk(chunk);
        chunks.add(chunk);
        if (descriptor.singleState()) {
          chunk.setFlatSingleValue(0);
          chunk.setCount(1);
        }
      }
      WorkerContext worker =
          new WorkerContext(context, pipeline, index, scope, resultSet, chunks, profile);
      worker.retainChunks(retained);
      OperatorLocalState instance = null;
      StageBindings bindings = context.stageBindings();
      int boundUntil = -1;
      int creating = QueryExecutionException.NO_OPERATOR;
      List<PhysicalOperator> operators = pipeline.operators();
      for (int i = 0; i < operators.size(); i++) {
        PhysicalOperator operator = operators.get(i);
        creating = operator.id();
        if (i <= boundUntil) {
          continue;
        }
        RegionStage stage = bindings.stageAt(operator.id());
        try {
          if (stage != null) {
            boundUntil =
                i + Task.regionStartingAt(pipeline, operator.id()).operatorIds().size() - 1;
            instance = stage.createLocalState(worker, instance);
          } else {
            instance = operator.createLocalState(worker, instance);
          }
        } catch (QueryExecutionException failure) {
          throw failure;
        } catch (RuntimeException | Error failure) {
          throw QueryExecutionException.failed(failure, creating, pipeline.id());
        }
        instances.add(instance);
      }
      sink = (ResultCollector.RootSink) instance;
      workerContext = worker;
      return creating;
    }

    private void endSegment(
        TaskWorkerEvent segmentEvent,
        long cpuStart,
        long allocatedStart,
        boolean timed,
        long submitted,
        long started,
        boolean builds) {
      cpuNanos += THREADS.getCurrentThreadCpuTime() - cpuStart;
      if (segmentEvent == null) {
        return;
      }
      segmentEvent.end();
      if (segmentEvent.shouldCommit()) {
        segmentEvent.executionId = context.executionId();
        segmentEvent.pipelineId = pipeline.id();
        segmentEvent.workerIndex = index;
        segmentEvent.morsels =
            profile == null
                ? 0
                : profile.get(QueryProfile.Metric.MORSELS, pipeline.operators().getFirst().id());
        segmentEvent.allocatedBytes = THREADS.getCurrentThreadAllocatedBytes() - allocatedStart;
        if (timed) {
          long ended = System.nanoTime();
          segmentEvent.queuedNanos = QueueTiming.queuedSince(submitted, started);
          if (builds) {
            long firstClaim =
                workerContext == null ? ended : workerContext.morsels().firstClaimNanos(ended);
            segmentEvent.setupNanos = firstClaim - started;
          }
        }
        segmentEvent.commit();
      }
    }

    /**
     * Closes the instances (sink to source), including the sink's current and held batches, the
     * result set, and the scope, exactly once; returns the first failure instead of throwing.
     */
    RuntimeException closeState() {
      if (closed) {
        return null;
      }
      closed = true;
      RuntimeException cleanup = null;
      for (int i = instances.size() - 1; i >= 0; i--) {
        cleanup = Cleanup.close(instances.get(i), cleanup);
      }
      if (retained != null) {
        // The retained set's chunks stay open: the execution keeps them for the cache after a
        // normal end and closes them otherwise.
        if (resultSet != null) {
          resultSet.closeExcept(retained.resultChunks);
        }
        try {
          context.workerChunksEnded(retained);
        } catch (RuntimeException failure) {
          cleanup = cleanup == null ? failure : cleanup;
        }
        retained = null;
      } else {
        cleanup = Cleanup.close(resultSet, cleanup);
      }
      cleanup = Cleanup.close(scope, cleanup);
      return cleanup;
    }
  }
}
