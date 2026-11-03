package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProcessor;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.transaction.ReadOnlyTransaction;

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

  private final Database database;
  private final Connection connection;
  private final PreparedStatement statement;
  private final QueryEvent event;
  private final ReadOnlyTransaction transaction;
  private final MemoryScope queryScope;
  private final MemoryGovernor governor;
  private final ExecutionContext context;

  StreamingExecution(
      Database database,
      Connection connection,
      PreparedStatement statement,
      QueryEvent event,
      ReadOnlyTransaction transaction,
      MemoryScope queryScope,
      MemoryGovernor governor,
      ExecutionContext context) {
    this.database = database;
    this.connection = connection;
    this.statement = statement;
    this.event = event;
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
    RuntimeException result = closeQueryScope(queryScope, failure);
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
    } finally {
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

  private void commitQueryEvent(boolean succeeded) {
    event.end();
    if (!event.shouldCommit()) {
      return;
    }
    QueryProfile profile = context.profile();
    int pipelines = statement.plan().pipelines().size();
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
            ? profile.get(QueryProfile.Metric.OUTPUT_ROWS, statement.plan().root().id())
            : 0;
    event.memoryHighWaterBytes = memory.highWaterBytes();
    event.arenasCreated = memory.arenasCreated();
    event.copiedDecodeBytes = memory.decodedCopyBytes();
    event.copiedCompactBytes = memory.compactedBytes();
    event.copiedInteropBytes = memory.interopCopyBytes();
    event.copiedSpillBytes = memory.spillCopyBytes();
    event.copiedGrowBytes = memory.growCopyBytes();
    event.copiedResultBytes = memory.resultCopyBytes();
    event.failed = !succeeded;
    event.commit();
  }
}
