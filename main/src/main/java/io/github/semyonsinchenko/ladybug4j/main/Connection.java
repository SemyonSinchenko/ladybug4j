package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.processor.CollectedTable;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProcessor;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import io.github.semyonsinchenko.ladybug4j.transaction.ReadOnlyTransaction;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A session over a read-only database: prepares Cypher text through parse, bind, plan, optimize
 * with collected statistics, physical mapping, and code generation preparation, each timed as a JFR
 * prepare-phase event, and executes prepared statements, each emitting one JFR query event. This is
 * the only place the optimizer and the processor meet.
 *
 * <p>Native counterpart: {@code src/include/main/connection.h}. {@link #interrupt()} cancels the
 * running execution, which then fails with the stable cancellation diagnostic.
 *
 * <p>Lifetime: one session ({@code EXECUTION_GLOBAL}); it borrows its database. Executions run one
 * at a time per connection; a concurrent second execution is rejected.
 */
public final class Connection implements AutoCloseable {

  private final Database database;
  private final AtomicBoolean executing = new AtomicBoolean();
  private final AtomicReference<ExecutionContext> running = new AtomicReference<>();
  private volatile boolean closed;

  Connection(Database database) {
    this.database = database;
  }

  /**
   * Prepares {@code query}: a single read-only statement.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException with the
   *     stable diagnostic of a deferred operator (for example {@code LBJ-processor-hash-join}) or
   *     of any earlier unsupported stage
   * @throws QueryExecutionException with {@link QueryExecutionException#CANCELLED} when the calling
   *     thread is interrupted while preparation reads pages; the interrupt status stays set
   */
  public PreparedStatement prepare(String query) {
    requireOpen();
    long statementId = database.nextStatementId();
    PreparePhaseEvent.Recorder phases = new PreparePhaseEvent.Recorder(statementId);
    try {
      phases.begin(PreparePhaseEvent.Phase.PARSE);
      List<Statement> statements = Parser.parseQuery(query);
      if (statements.size() != 1) {
        throw new IllegalArgumentException(
            "prepare takes exactly one statement, got " + statements.size());
      }
      phases.begin(PreparePhaseEvent.Phase.BIND);
      BoundStatement bound =
          Binder.bind(statements.getFirst(), database.catalog(), FunctionRegistry.builtIn());
      phases.begin(PreparePhaseEvent.Phase.STATISTICS);
      PlannerStatistics statistics = database.statistics().collect(bound);
      phases.begin(PreparePhaseEvent.Phase.PLAN);
      LogicalPlan reference = Planner.plan(bound);
      phases.begin(PreparePhaseEvent.Phase.OPTIMIZE);
      LogicalPlan plan =
          Optimizer.optimize(bound, reference, Optional.of(statistics), statistics.snapshotId())
              .plan();
      phases.begin(PreparePhaseEvent.Phase.MAP);
      PhysicalPlan physical = PhysicalMapper.map(plan, database.storage());
      phases.begin(PreparePhaseEvent.Phase.CODEGEN);
      StatementStages stages = database.codegen().prepare(physical);
      phases.end(false);
      return new PreparedStatement(statementId, query, physical, stages);
    } catch (CancellationException cancelled) {
      phases.end(true);
      // A caller interrupted while preparation reads pages, such as planner statistics, fails
      // with the same stable diagnostic as an interrupted execution. Other cancellations, such as
      // a closed database, keep their own exception.
      if (Thread.currentThread().isInterrupted()) {
        throw QueryExecutionException.failed(
            cancelled, QueryExecutionException.NO_OPERATOR, QueryExecutionException.NO_OPERATOR);
      }
      throw cancelled;
    } catch (RuntimeException | Error failure) {
      phases.end(true);
      throw failure;
    }
  }

  /** A statement over an already mapped plan, with this database's code generation state. */
  PreparedStatement prepare(String query, PhysicalPlan physical) {
    requireOpen();
    return new PreparedStatement(
        database.nextStatementId(), query, physical, database.codegen().prepare(physical));
  }

  /** Prepares and executes {@code query}. */
  public QueryResult query(String query) {
    return execute(prepare(query));
  }

  /**
   * Executes {@code statement} in a fresh read-only transaction and query scope, both closed before
   * returning; the result owns its rows until closed. A connection runs one execution at a time.
   * The statement's region bindings are read once, after the connection claimed the execution and
   * before the snapshot is acquired; in tiered mode that is where a statement reaching its
   * threshold compiles. A rejected concurrent call does not count as an execution.
   *
   * <p>Before anything runs, the query's governor is created as an {@code EXECUTION} child of the
   * database budget named {@code query <executionId>}, and reserves its minimum of one worker
   * credit chunk per worker, waiting up to the memory wait timeout. The governor closes after the
   * query scope; a successful result's bytes then move, without waiting, to the {@code
   * CLIENT_RESULTS} holder {@code result <executionId>} and stay there until the result closes. A
   * failed or cancelled execution creates no result holder.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException for a failure or
   *     cancellation, with no partial result; a leak reported by the query scope's closure is
   *     attached to it as suppressed rather than replacing it. A query that cannot obtain its
   *     minimum memory fails with {@link QueryExecutionException#MEMORY_LIMIT} before any operator
   *     runs
   * @throws IllegalStateException if this connection is already executing a statement
   */
  public QueryResult execute(PreparedStatement statement) {
    requireOpen();
    database.requireOpen();
    if (!executing.compareAndSet(false, true)) {
      throw new IllegalStateException("connection is already executing a statement");
    }
    try {
      return executeExclusive(statement);
    } finally {
      executing.set(false);
    }
  }

  /**
   * {@link #execute} once this connection has claimed its single execution slot. After a success
   * the governor closes, the result's bytes move from the query holder to {@code result
   * <executionId>} in {@code CLIENT_RESULTS}, and only then is the governor counted closed, so
   * {@link Database#close()} never closes the budget between the two.
   */
  private QueryResult executeExclusive(PreparedStatement statement) {
    QueryEvent event = new QueryEvent();
    event.begin();
    StageBindings bindings = statement.stages().bindingsForExecution();
    long executionId = database.nextExecutionId();
    database.governorOpened();
    MemoryGovernor governor;
    try {
      governor = admitQuery(executionId);
    } catch (RuntimeException | Error admissionFailure) {
      database.governorClosed();
      throw admissionFailure;
    }
    Executed executed;
    try {
      executed = executeAdmitted(statement, event, bindings, executionId, governor);
    } catch (RuntimeException | Error failure) {
      governor.close();
      database.governorClosed();
      throw failure;
    }
    try {
      governor.close();
      MemoryManager.Holder holder =
          moveToClientResults(database.memory(), governor.holder(), executed.rows(), executionId);
      return new QueryResult(
          executed.rows(), holder, executed.profile(), statement.plan(), executionId);
    } finally {
      database.governorClosed();
    }
  }

  /** The successful rows of one execution and its profile. */
  private record Executed(CollectedTable rows, QueryProfile profile) {}

  /**
   * Moves the closed query holder's bytes to {@code CLIENT_RESULTS} as {@code result
   * <executionId>}. No other thread can release them meanwhile: the workers are joined, the query
   * scope closed without a leak, and the rows are not yet returned. So the holder's bytes are
   * exactly the rows' retained bytes; a mismatch closes the rows and fails deterministically
   * instead of misattributing bytes.
   *
   * @throws IllegalStateException if the holder's bytes differ from the rows' retained bytes
   */
  static MemoryManager.Holder moveToClientResults(
      MemoryManager memory, MemoryManager.Holder holder, CollectedTable rows, long executionId) {
    try {
      long held = holder.bytes();
      long retained = rows.retainedBytes();
      if (held != retained) {
        throw new IllegalStateException(
            "query "
                + executionId
                + " holder holds "
                + held
                + " bytes but its result retains "
                + retained
                + "; the result is closed rather than misattributed");
      }
      memory.moveToPool(holder, MemoryPool.CLIENT_RESULTS, "result " + executionId);
      return holder;
    } catch (RuntimeException | Error failure) {
      try {
        rows.close();
      } catch (RuntimeException | Error closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  private Executed executeAdmitted(
      PreparedStatement statement,
      QueryEvent event,
      StageBindings bindings,
      long executionId,
      MemoryGovernor governor) {
    try (ReadOnlyTransaction transaction = ReadOnlyTransaction.open(database.file())) {
      MemoryScope queryScope = MemoryScope.create("query", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction,
              governor,
              queryScope,
              database.options().execution(),
              bindings,
              executionId);
      Throwable failure = null;
      CollectedTable rows = null;
      running.set(context);
      // Pairs with close(): it writes closed and then reads running, while this writes running and
      // then reads closed, so a close racing this start is observed by at least one side.
      if (closed) {
        context.cancel();
      }
      try {
        database.executionStarted(context);
        rows = new QueryProcessor(database.scheduler()).execute(statement.plan(), context);
      } catch (RuntimeException | Error executionFailure) {
        failure = executionFailure;
      } finally {
        database.executionFinished(context);
        running.set(null);
      }
      failure = closeQueryScope(queryScope, failure, rows);
      commitQueryEvent(
          event, statement, context, governor.metrics(), failure == null ? rows : null);
      if (failure instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (failure instanceof Error error) {
        throw error;
      }
      return new Executed(rows, context.profile());
    }
  }

  /**
   * Creates the query governor and reserves its minimum: one worker credit chunk per worker, capped
   * at the effective per-query limit.
   *
   * @throws QueryExecutionException with {@link QueryExecutionException#MEMORY_LIMIT} when the
   *     minimum is not available within the memory wait timeout
   */
  private MemoryGovernor admitQuery(long executionId) {
    long limit = database.memory().queryLimitBytes();
    long floor =
        Math.min(
            limit,
            (long) database.options().execution().maxThreads() * Limits.WORKER_CREDIT_CHUNK_BYTES);
    try {
      return MemoryGovernor.child(
          database.memory(),
          MemoryPool.EXECUTION,
          "query " + executionId,
          limit,
          floor,
          new MemoryMetrics());
    } catch (RuntimeException admissionFailure) {
      throw QueryExecutionException.failed(
          admissionFailure, QueryExecutionException.NO_OPERATOR, -1);
    }
  }

  /** Commits the execution's query event; {@code rows} is null for a failed execution. */
  private static void commitQueryEvent(
      QueryEvent event,
      PreparedStatement statement,
      ExecutionContext context,
      MemoryMetrics metrics,
      CollectedTable rows) {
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
    MemoryMetrics.Snapshot memory = metrics.snapshot();
    event.executionId = context.executionId();
    event.statementId = statement.statementId();
    event.workers = workers;
    event.pipelines = pipelines;
    event.rows = rows == null ? 0 : rows.rowCount();
    event.memoryHighWaterBytes = memory.highWaterBytes();
    event.copiedDecodeBytes = memory.decodedCopyBytes();
    event.copiedCompactBytes = memory.compactedBytes();
    event.copiedInteropBytes = memory.interopCopyBytes();
    event.copiedSpillBytes = memory.spillCopyBytes();
    event.copiedGrowBytes = memory.growCopyBytes();
    event.copiedResultBytes = memory.resultCopyBytes();
    event.failed = rows == null;
    event.commit();
  }

  /**
   * Closes the query scope after an execution and returns what {@link #execute} must throw, or
   * null. A scope failure, such as the leak report of a worker abandoned after a join timeout,
   * never replaces the execution's failure: it is attached as suppressed. After a success it
   * becomes the failure, and the rows are closed so no result escapes.
   */
  static Throwable closeQueryScope(MemoryScope queryScope, Throwable failure, CollectedTable rows) {
    try {
      queryScope.close();
    } catch (RuntimeException | Error closeFailure) {
      if (failure != null) {
        failure.addSuppressed(closeFailure);
        return failure;
      }
      if (rows != null) {
        try {
          rows.close();
        } catch (RuntimeException | Error rowsFailure) {
          closeFailure.addSuppressed(rowsFailure);
        }
      }
      return closeFailure;
    }
    return failure;
  }

  /** Cancels the running execution, if any; callable from any thread. */
  public void interrupt() {
    ExecutionContext context = running.get();
    if (context != null) {
      context.cancel();
    }
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("connection is closed");
    }
  }

  /**
   * Closes the session and cancels its running execution, including one that has entered {@link
   * #execute} but not yet started its operators; it fails with the stable cancellation diagnostic.
   * Never waits. The database stays open. Idempotent; callable from any thread.
   */
  @Override
  public void close() {
    closed = true;
    interrupt();
  }
}
