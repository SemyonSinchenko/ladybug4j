package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProcessor;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.ReadOnlyTransaction;
import java.lang.management.ManagementFactory;

/**
 * The execution-side resources of one streamed query: its read-only transaction, query scope, query
 * governor, execution context, its connection's execution slot, and its JFR query event. They end
 * with production, not with the result's consumer: {@link #productionEnded} runs exactly once, on
 * whichever thread ends production, and closes the query scope, then the transaction, commits the
 * query event, closes the governor, releases the slot, and unregisters the execution from its
 * database.
 *
 * <p>Lifetime: from {@link Connection#execute} until production ended ({@code EXECUTION_GLOBAL}).
 */
final class StreamingExecution implements QueryProcessor.ProductionEnd {

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

  /**
   * The calling thread of {@link Connection#execute} and its CPU time when the execution began;
   * taken only while the query event is enabled.
   */
  record CallerTiming(long threadId, long cpuStartNanos) {

    /**
     * The calling thread's timing, or {@code null} while {@code event} is disabled or absent (null
     * without {@code jdk.jfr}).
     */
    static CallerTiming startIfEnabled(QueryEvent event) {
      if (event == null || !event.isEnabled()) {
        return null;
      }
      return new CallerTiming(Thread.currentThread().threadId(), THREADS.getCurrentThreadCpuTime());
    }

    /** The calling thread's CPU time since the start; 0 once that thread ended. */
    long cpuNanos() {
      long now = THREADS.getThreadCpuTime(threadId);
      return now < 0 ? 0 : now - cpuStartNanos;
    }
  }

  private final Database database;
  private final Connection connection;
  private final PreparedStatement statement;
  private final PhysicalPlan plan;
  private final QueryEvent event;
  private final CallerTiming callerTiming;
  private final ReadOnlyTransaction transaction;
  private final MemoryScope queryScope;
  private final MemoryGovernor governor;
  private final ExecutionContext context;

  StreamingExecution(
      Database database,
      Connection connection,
      PreparedStatement statement,
      PhysicalPlan plan,
      QueryEvent event,
      CallerTiming callerTiming,
      ReadOnlyTransaction transaction,
      MemoryScope queryScope,
      MemoryGovernor governor,
      ExecutionContext context) {
    this.database = database;
    this.connection = connection;
    this.statement = statement;
    this.plan = plan;
    this.event = event;
    this.callerTiming = callerTiming;
    this.transaction = transaction;
    this.queryScope = queryScope;
    this.governor = governor;
    this.context = context;
  }

  ExecutionContext context() {
    return context;
  }

  /**
   * Ends the execution's resources. A scope failure, such as the leak report of a worker abandoned
   * after a join timeout, never replaces the execution's failure: it is attached as suppressed;
   * after a success it becomes the stream's failure.
   */
  @Override
  public RuntimeException productionEnded(RuntimeException failure) {
    RuntimeException result = failure;
    try {
      // The workers' retained chunks go back to the statement only after a normal end.
      context.endRetainedChunks(failure == null);
    } catch (RuntimeException retainFailure) {
      result = attach(result, retainFailure);
    }
    try {
      // Every worker was joined and every shared state closed: the plan drops what is left and
      // removes the execution's spill files before the scope and the governor close.
      if (context.memoryPlan() != null) {
        context.memoryPlan().close();
      }
    } catch (RuntimeException planFailure) {
      result = attach(result, planFailure);
    }
    result = closeQueryScope(queryScope, result);
    try {
      transaction.close();
    } catch (RuntimeException | Error closeFailure) {
      result = attach(result, closeFailure);
    }
    try {
      commitQueryEvent(result == null);
    } catch (RuntimeException eventFailure) {
      result = attach(result, eventFailure);
    }
    try {
      governor.close();
    } catch (RuntimeException regionLeak) {
      // An execution region with open members stays accounted as leaked.
      result = attach(result, regionLeak);
    } finally {
      recordExecutionMemory();
      database.governorClosed();
      database.executionFinished(context);
      connection.executionEnded(context);
    }
    return result;
  }

  /**
   * Closes the query scope after production and returns the stream's failure: a scope failure is
   * attached to {@code failure} as suppressed, or becomes the failure after a success.
   */
  static RuntimeException closeQueryScope(MemoryScope queryScope, RuntimeException failure) {
    try {
      queryScope.close();
    } catch (RuntimeException | Error closeFailure) {
      return attach(failure, closeFailure);
    }
    return failure;
  }

  private static RuntimeException attach(RuntimeException primary, Throwable next) {
    if (primary == null) {
      return next instanceof RuntimeException runtime ? runtime : new IllegalStateException(next);
    }
    primary.addSuppressed(next);
    return primary;
  }

  /** Records the governor's arena and region counters in the profile once the governor closed. */
  private void recordExecutionMemory() {
    QueryProfile profile = context.profile();
    if (profile == null) {
      return;
    }
    MemoryMetrics metrics = governor.metrics();
    profile.recordExecutionMemory(
        new QueryProfile.ExecutionMemory(
            metrics.ownersAllocated(),
            metrics.arenasCreated(),
            metrics.arenasClosed(),
            governor.region() == null ? null : metrics.regionSnapshot()));
  }

  private void commitQueryEvent(boolean succeeded) {
    // Read before the event ends, so neither timing runs past its duration.
    long callerCpu = callerTiming == null ? 0 : callerTiming.cpuNanos();
    long resultWait = callerTiming == null ? 0 : context.resultWaitNanos();
    if (event == null) {
      return;
    }
    event.end();
    if (!event.shouldCommit()) {
      return;
    }
    QueryProfile profile = context.profile();
    int pipelines = plan.pipelines().size();
    int workers = 0;
    for (int pipeline = 0; profile != null && pipeline < pipelines; pipeline++) {
      workers = Math.max(workers, profile.pipelineWorkers(pipeline));
    }
    MemoryMetrics.Snapshot memory = governor.metrics().snapshot();
    event.executionId = context.executionId();
    event.statementId = statement.statementId();
    event.workers = workers;
    event.pipelines = pipelines;
    event.rows =
        succeeded && profile != null
            ? profile.get(QueryProfile.Metric.OUTPUT_ROWS, plan.root().id())
            : 0;
    event.memoryHighWaterBytes = memory.highWaterBytes();
    event.arenasCreated = memory.arenasCreated();
    event.copiedDecodeBytes = memory.decodedCopyBytes();
    event.copiedCompactBytes = memory.compactedBytes();
    event.copiedInteropBytes = memory.interopCopyBytes();
    event.copiedSpillBytes = memory.spillCopyBytes();
    event.copiedGrowBytes = memory.growCopyBytes();
    event.copiedResultBytes = memory.resultCopyBytes();
    event.callerCpuNanos = callerCpu;
    event.resultWaitNanos = resultWait;
    event.failed = !succeeded;
    event.commit();
  }
}
