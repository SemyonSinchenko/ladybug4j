package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.spill.QueryMemoryPlan;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.processor.result.ArrowResultFormat;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHandOff;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import io.github.semyonsinchenko.ladybug4j.processor.result.RetainedChunks;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanPredicateOrders;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;

/**
 * The state of one execution of a physical plan: the read-only transaction whose snapshot every
 * scan uses, the query memory governor and scope, the shared operator states indexed by operator
 * ID, the first error, the cancellation flag, one early-completion cell per pipeline, and the
 * profile.
 *
 * <p>Native counterpart: {@code ExecutionContext} of {@code src/include/processor} together with
 * the client context's interrupt flag. {@link #cancel()} may be called from any thread, for example
 * by {@code Connection.interrupt}; workers observe it once per batch and once per morsel.
 *
 * <p>Lifetime: one execution ({@code EXECUTION_GLOBAL}). The transaction, governor, and query scope
 * are borrowed; the caller opens and closes them. Shared states are created by the coordinating
 * thread before a pipeline's workers start and closed by the thread that ends production, so
 * workers see them through the scheduler's happens-before edges. Once the root pipeline streams,
 * every cancellation and recorded failure also runs its hook, so a stream whose workers are all
 * parked still ends.
 */
public final class ExecutionContext {

  private final Transaction transaction;
  private final MemoryGovernor governor;
  private final MemoryScope queryScope;
  private final ExecutionOptions options;
  // The sink worker slots of the pipeline creating its shared states; 0 by default.
  private int workerSlots;
  private final StageBindings stageBindings;
  private final long executionId;
  private final ExecutionParameters parameters;
  private final AtomicReference<QueryExecutionException> firstError = new AtomicReference<>();
  private volatile boolean cancelled;
  private volatile int runningPipeline = QueryExecutionException.NO_PIPELINE;
  // The error cancel() recorded; a cancellation reported where a worker observed it refines it.
  private volatile QueryExecutionException cancelRequest;
  private volatile Runnable cancelHook;
  private volatile LongConsumer cancelListener;
  private volatile ResultHolder results;
  private ResultHandOff<?> handOff;
  private ResultFormat resultFormat = ArrowResultFormat.INSTANCE;
  private boolean timedResultWaits;
  private boolean timedOperators;
  private OperatorSharedState[] sharedStates;

  /** The memory planner's view of this execution; {@code null} without one. */
  private QueryMemoryPlan memoryPlan;

  /** Which shared states closed; a read after close fails instead of touching freed memory. */
  private boolean[] closedStates;

  private PipelineCompletion[] completions;
  private PhysicalPlan plan;
  private QueryProfile profile;
  private long deadlineNanos;
  private boolean started;
  private boolean liveApplied;
  // The statement's retained-chunk cache, or null, and the sets workers gave back,
  // kept for the cache only once the whole execution ended normally.
  private RetainedChunks retainedChunks;
  private final List<RetainedChunks.WorkerChunks> givenBack = new ArrayList<>();
  // The measured scan predicate orders: the statement's, or this execution's own without one.
  private ScanPredicateOrders scanPredicateOrders = new ScanPredicateOrders();

  private ExecutionContext(
      Transaction transaction,
      MemoryGovernor governor,
      MemoryScope queryScope,
      ExecutionOptions options,
      StageBindings stageBindings,
      long executionId,
      ExecutionParameters parameters) {
    this.transaction = transaction;
    this.governor = governor;
    this.queryScope = queryScope;
    this.options = options;
    this.stageBindings = stageBindings;
    this.executionId = executionId;
    this.parameters = parameters;
  }

  /**
   * Creates the context of one execution. Nothing is allocated until {@link QueryProcessor#start}
   * runs.
   */
  public static ExecutionContext create(
      Transaction transaction,
      MemoryGovernor governor,
      MemoryScope queryScope,
      ExecutionOptions options) {
    return create(transaction, governor, queryScope, options, StageBindings.NONE);
  }

  /**
   * Creates the context of one execution whose bound regions run on {@code stageBindings} instead
   * of their operators. Nothing is allocated until {@link QueryProcessor#start} runs.
   */
  public static ExecutionContext create(
      Transaction transaction,
      MemoryGovernor governor,
      MemoryScope queryScope,
      ExecutionOptions options,
      StageBindings stageBindings) {
    return create(transaction, governor, queryScope, options, stageBindings, 0);
  }

  /**
   * Creates the context of one execution with the database-assigned {@code executionId} that its
   * JFR events carry; 0 means unassigned. Nothing is allocated until {@link QueryProcessor#start}
   * runs.
   */
  public static ExecutionContext create(
      Transaction transaction,
      MemoryGovernor governor,
      MemoryScope queryScope,
      ExecutionOptions options,
      StageBindings stageBindings,
      long executionId) {
    return create(
        transaction,
        governor,
        queryScope,
        options,
        stageBindings,
        executionId,
        ExecutionParameters.NONE);
  }

  /**
   * Creates the context of one execution whose query parameters have the values {@code parameters},
   * indexed as the plan's parameter descriptions index them. Nothing is allocated until {@link
   * QueryProcessor#start} runs.
   */
  public static ExecutionContext create(
      Transaction transaction,
      MemoryGovernor governor,
      MemoryScope queryScope,
      ExecutionOptions options,
      StageBindings stageBindings,
      long executionId,
      ExecutionParameters parameters) {
    if (transaction == null
        || governor == null
        || queryScope == null
        || options == null
        || stageBindings == null
        || parameters == null) {
      throw new IllegalArgumentException(
          "transaction, governor, scope, options, stage bindings, and parameters are required");
    }
    return new ExecutionContext(
        transaction, governor, queryScope, options, stageBindings, executionId, parameters);
  }

  /** The query parameter values of this execution. */
  public ExecutionParameters parameters() {
    return parameters;
  }

  /** The execution ID every JFR event of this execution carries; 0 when unassigned. */
  public long executionId() {
    return executionId;
  }

  /** The storage snapshot token every scan and lookup of this execution uses. */
  public ReadSnapshot snapshot() {
    return transaction.snapshot().storage();
  }

  /** The query memory governor. */
  public MemoryGovernor governor() {
    return governor;
  }

  /** The query scope; worker and sink scopes are its children. */
  public MemoryScope queryScope() {
    return queryScope;
  }

  /** The execution limits. */
  public ExecutionOptions options() {
    return options;
  }

  /** The row capacity of every vector and chunk of this execution. */
  public int vectorCapacity() {
    return options.vectorCapacity();
  }

  /** The region stages of this execution; fixed for all of its workers and batches. */
  public StageBindings stageBindings() {
    return stageBindings;
  }

  /**
   * Requests cancellation; idempotent and callable from any thread. Ends the memory waits of the
   * query governor and of the result holder's governor as well, so a worker waiting for the
   * database budget stops within one poll interval.
   *
   * <p>The cancellation becomes the execution's error unless an earlier one was recorded, before
   * the flag rises: a failure a worker raises after observing the flag, or that cleanup raises,
   * never replaces it. It names the pipeline running when it was requested; the cancellation an
   * operator reports when it observes the flag may replace it with that operator and pipeline.
   */
  public void cancel() {
    QueryExecutionException request =
        QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, runningPipeline);
    // Published before the compare-and-set, so a refinement never misses it; unused if the CAS
    // fails.
    cancelRequest = request;
    firstError.compareAndSet(null, request);
    cancelled = true;
    cancelWaits();
    runCancelHook();
    notifyCancellation();
  }

  /**
   * Installs the code generation backend's cleanup for a cancelled execution, called once per
   * cancellation with this execution's ID. A backend that queued a compile can drop the request
   * when this execution was its last waiter; the processor never depends on the backend.
   */
  public void onCancellation(LongConsumer listener) {
    this.cancelListener = listener;
  }

  private void notifyCancellation() {
    LongConsumer listener = cancelListener;
    if (listener != null) {
      listener.accept(executionId);
    }
  }

  /** Pipeline {@code pipelineId} starts; a later cancellation names it. */
  void pipelineStarting(int pipelineId) {
    runningPipeline = pipelineId;
  }

  /** Ends the memory waits of the query governor and of the result holder's governor. */
  private void cancelWaits() {
    governor.cancelWaits();
    ResultHolder holder = results;
    if (holder != null) {
      holder.governor().cancelWaits();
    }
  }

  /**
   * Installs the streamed root pipeline's hook, which every later cancellation and failure runs on
   * its own thread after raising the flag.
   */
  void installCancelHook(Runnable hook) {
    cancelHook = hook;
  }

  private void runCancelHook() {
    Runnable hook = cancelHook;
    if (hook != null) {
      hook.run();
    }
  }

  /** The streamed root pipeline's hand-off; set before the root pipeline's shared states. */
  public ResultHandOff<?> handOff() {
    if (handOff == null) {
      throw new IllegalStateException("the execution has no result stream");
    }
    return handOff;
  }

  /** The format the root result collector writes; the built-in Arrow format unless set. */
  public ResultFormat resultFormat() {
    return resultFormat;
  }

  void resultFormat(ResultFormat format) {
    if (format == null) {
      throw new IllegalArgumentException("format");
    }
    this.resultFormat = format;
  }

  void streamInto(ResultHandOff<?> handOff) {
    this.handOff = handOff;
    if (timedResultWaits) {
      handOff.timeWaits();
    }
  }

  /**
   * Sums the consumer's waits for result batches, for the query event; call before {@link
   * QueryProcessor#start}. Without it, no wait reads a clock.
   */
  public void timeResultWaits() {
    timedResultWaits = true;
  }

  /**
   * Records every operator's {@link QueryProfile.Metric#TIME_NANOS time}, for a profiled execution;
   * call before {@link QueryProcessor#start}. Without it no operator reads a clock per batch, as
   * native times operators only under {@code PROFILE}; the other metrics are recorded either way.
   */
  public void timeOperators() {
    timedOperators = true;
  }

  /**
   * Whether {@link #timeOperators} was called, or the JFR operator-morsel event, which reports the
   * operators' times, is enabled; read once per worker.
   */
  public boolean timesOperators() {
    return timedOperators || (PlatformSupport.JFR && new OperatorMorselEvent().isEnabled());
  }

  /**
   * The consumer's summed waits for result batches so far, a wait in progress counted up to now; 0
   * unless {@link #timeResultWaits} was called or before the result stream exists. Callable from
   * any thread once {@link QueryProcessor#start} returned or production ended.
   */
  public long resultWaitNanos() {
    ResultHandOff<?> stream = handOff;
    return stream == null ? 0 : stream.waitedNanos();
  }

  /** The holder that reserves this execution's result batches; set when the execution starts. */
  public ResultHolder results() {
    if (results == null) {
      throw new IllegalStateException("the execution has no result holder");
    }
    return results;
  }

  /** Whether cancellation was requested or a worker failed. */
  public boolean isCancelled() {
    return cancelled;
  }

  /** The profile; complete once production ended. */
  public QueryProfile profile() {
    return profile;
  }

  /**
   * Overwrites each adaptive region's execution-start report with the live status, compile time,
   * and queue wait it reached when production ends; idempotent. Runs on the thread that ends
   * production, after every worker was joined, so a volatile read of each live source is enough.
   */
  public void applyLiveRegions() {
    if (liveApplied || profile == null) {
      return;
    }
    liveApplied = true;
    for (Map.Entry<Integer, RegionStatusSource> entry : stageBindings.live().entrySet()) {
      RegionStatusSource source = entry.getValue();
      profile.recordRegion(
          entry.getKey(), source.status(), source.compileNanos(), source.queueWaitNanos(), true);
    }
  }

  /**
   * Lets this execution's workers take their chunks from, and give them back to, the prepared
   * statement's {@code cache}; call before the execution starts.
   */
  public void retainChunksIn(RetainedChunks cache) {
    if (started) {
      throw new IllegalStateException("chunk retention is set before the execution starts");
    }
    this.retainedChunks = cache;
  }

  /**
   * Lets this execution's scans follow and refine the prepared statement's measured predicate
   * orders; call before the execution starts. Without it the execution keeps its own.
   */
  public void keepScanPredicateOrdersIn(ScanPredicateOrders orders) {
    if (started) {
      throw new IllegalStateException("scan predicate orders are set before the execution starts");
    }
    this.scanPredicateOrders = orders;
  }

  /** The measured scan predicate orders this execution's scans follow. */
  public ScanPredicateOrders scanPredicateOrders() {
    return scanPredicateOrders;
  }

  /** The statement's retained-chunk cache, or null when this execution allocates per execution. */
  RetainedChunks retainedChunks() {
    return retainedChunks;
  }

  /**
   * A worker's set after the worker closed its operators: kept until production ends when every
   * buffer is still the cache's, closed otherwise. Any worker thread may call it.
   */
  void workerChunksEnded(RetainedChunks.WorkerChunks set) {
    if (set.endExecution()) {
      synchronized (givenBack) {
        givenBack.add(set);
      }
    } else {
      set.cache.refuse(set);
    }
  }

  /**
   * Once production ended: gives the workers' sets back to the cache after a normal end ({@code
   * succeeded}) and closes them otherwise; idempotent. Runs on the thread that ends production.
   */
  public void endRetainedChunks(boolean succeeded) {
    List<RetainedChunks.WorkerChunks> sets;
    synchronized (givenBack) {
      sets = new ArrayList<>(givenBack);
      givenBack.clear();
    }
    for (RetainedChunks.WorkerChunks set : sets) {
      if (succeeded && firstError.get() == null && !cancelled) {
        set.cache.giveBack(set, plan, stageBindings);
      } else {
        set.cache.discard(set);
      }
    }
  }

  /** Starts an execution whose root is not streamed, such as a test plan rooted at a test sink. */
  void start(PhysicalPlan plan) {
    start(plan, null);
  }

  void start(PhysicalPlan plan, ResultHolder results) {
    if (started) {
      throw new IllegalStateException("an execution context runs one execution");
    }
    started = true;
    this.plan = plan;
    this.results = results;
    if (retainedChunks != null) {
      retainedChunks.beginExecution(plan, stageBindings);
    }
    sharedStates = new OperatorSharedState[plan.operatorCount()];
    closedStates = new boolean[plan.operatorCount()];
    completions = new PipelineCompletion[plan.pipelines().size()];
    for (int i = 0; i < completions.length; i++) {
      completions[i] = new PipelineCompletion();
    }
    profile = new QueryProfile(plan.operatorCount(), plan.pipelines().size());
    for (var region : stageBindings.reports().entrySet()) {
      profile.recordRegion(
          region.getKey(), region.getValue().status(), region.getValue().compileNanos());
    }
    deadlineNanos = System.nanoTime() + options.queryTimeout().toNanos();
  }

  /**
   * The early-completion cell of pipeline {@code pipelineId}; created when the execution starts, so
   * workers see it through the scheduler's happens-before edges.
   */
  PipelineCompletion completion(int pipelineId) {
    return completions[pipelineId];
  }

  /**
   * Gives this execution its memory plan: its spillable consumers register there and a pipeline
   * with spillable consumers waits there for their minimum. Called before {@link
   * QueryProcessor#start}; an execution without one, such as a test plan, spills nothing.
   */
  public void useMemoryPlan(QueryMemoryPlan plan) {
    if (started) {
      throw new IllegalStateException("the memory plan is set before the execution starts");
    }
    this.memoryPlan = plan;
  }

  /** The execution's memory plan, or {@code null} when it has none. */
  public QueryMemoryPlan memoryPlan() {
    return memoryPlan;
  }

  /**
   * The worker indexes a sink's shared state must accept: {@code maxThreads}, times the passes of
   * the pipeline whose shared states are being created.
   */
  public int workerSlots() {
    return workerSlots > 0 ? workerSlots : options.maxThreads();
  }

  /** Sets {@link #workerSlots()} while a pipeline creates its shared states; 0 resets it. */
  public void workerSlots(int slots) {
    this.workerSlots = slots;
  }

  /** The semi maskers targeting operator {@code operatorId}, in plan order. */
  public int[] maskersOf(int operatorId) {
    return plan.maskersOf(operatorId);
  }

  public long remainingNanos() {
    return deadlineNanos - System.nanoTime();
  }

  public OperatorSharedState sharedState(int operatorId) {
    OperatorSharedState state = sharedStates[operatorId];
    if (state == null) {
      throw new IllegalStateException("operator " + operatorId + " has no shared state yet");
    }
    if (closedStates[operatorId]) {
      throw new IllegalStateException(
          "the shared state of operator "
              + operatorId
              + " was closed after the last pipeline that declared reading it");
    }
    return state;
  }

  public void installSharedState(int operatorId, OperatorSharedState state) {
    sharedStates[operatorId] = state;
  }

  /**
   * Closes, in reverse operator-ID order, the shared states whose last reading pipeline is the
   * pipeline at {@code position}, which just finished and was finalized; the root pipeline's states
   * stay until production ends (pipeline-runtime "Shared state ends with its last reader").
   *
   * @return {@code failure}, with every close failure attached
   */
  RuntimeException closeSharedStatesEndingAt(int position, RuntimeException failure) {
    if (position >= plan.pipelines().size() - 1) {
      return failure;
    }
    for (int id = sharedStates.length - 1; id >= 0; id--) {
      OperatorSharedState state = sharedStates[id];
      if (state != null && !closedStates[id] && plan.sharedStateEnd(id) == position) {
        closedStates[id] = true;
        failure = Cleanup.close(state, failure);
      }
    }
    return failure;
  }

  /** The shared states by operator ID, closed ones included; for tests. */
  OperatorSharedState[] sharedStates() {
    return sharedStates;
  }

  /**
   * Closes every shared state still open, in reverse operator-ID order, when production ends.
   *
   * @return {@code failure}, with every close failure attached
   */
  RuntimeException closeOpenSharedStates(RuntimeException failure) {
    for (int id = sharedStates.length - 1; id >= 0; id--) {
      OperatorSharedState state = sharedStates[id];
      if (state != null && !closedStates[id]) {
        closedStates[id] = true;
        failure = Cleanup.close(state, failure);
      }
    }
    return failure;
  }

  /**
   * Keeps {@code failure} if it is the first one, or if it is a cancellation that refines the one
   * {@link #cancel()} recorded, and raises the cancellation flag, so siblings stop at their next
   * batch or morsel or memory wait poll.
   */
  public void recordFailure(QueryExecutionException failure) {
    if (!firstError.compareAndSet(null, failure)
        && QueryExecutionException.CANCELLED.equals(failure.diagnosticId())) {
      // Only a cancellation refines the requested one; any other failure after it loses.
      QueryExecutionException request = cancelRequest;
      if (request != null) {
        firstError.compareAndSet(request, failure);
      }
    }
    cancelled = true;
    cancelWaits();
    runCancelHook();
  }

  public QueryExecutionException firstError() {
    return firstError.get();
  }
}
