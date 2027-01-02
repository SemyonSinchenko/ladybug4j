package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterSignature;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.ExecutionRegion;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.spill.QueryMemoryPlan;
import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ConstantExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProcessor;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.StageBackend;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import io.github.semyonsinchenko.ladybug4j.processor.result.ArrowResultFormat;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultStream;
import io.github.semyonsinchenko.ladybug4j.processor.result.RetainedChunks;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.ReadOnlyTransaction;
import java.time.DateTimeException;
import java.util.ArrayList;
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
 * at a time per connection, from {@link #execute} until their production ended; a concurrent second
 * execution is rejected.
 */
public final class Connection implements AutoCloseable {

  /**
   * The documented heap allowance of one warm {@link #execute(PreparedStatement)} per physical
   * operator of the plan, drained to the end, counted on the calling thread and the worker threads
   * together: worker setup, operator local states, storage scan states with their scratch, the
   * result stream, and its batches. Scratch grows to the rows served, so the allowance does not
   * depend on the batch capacity. Allocation-budget tests assert against it; it is not a runtime
   * limit.
   */
  static final long EXECUTION_BUDGET_BYTES_PER_OPERATOR = 16 * 1024;

  /**
   * The documented allowance of native memory owners, counted by the segment scopes the query
   * governor's owners and leases open in the default lifetime mode, that one warm {@link
   * #execute(PreparedStatement)} creates per physical operator of the plan. Each owner opens and
   * closes one shared arena, a JVM thread handshake, so owners are grouped where rounding costs
   * nothing. Allocation-budget tests assert against it; it is not a runtime limit.
   */
  static final long EXECUTION_OWNERS_PER_OPERATOR = 4;

  private final Database database;
  private final AtomicBoolean executing = new AtomicBoolean();
  private final AtomicReference<ExecutionContext> running = new AtomicReference<>();
  private volatile boolean closed;
  private volatile String timeZone = "UTC";
  private volatile ResultFormat resultFormat;
  private volatile QueryAdmission.Waiter admissionWaiter;

  Connection(Database database) {
    this.database = database;
    this.resultFormat = database.options().resultFormats().named(ArrowResultFormat.NAME);
  }

  /** The session time zone, {@code UTC} unless {@link #setTimeZone} changed it. */
  public String timeZone() {
    return timeZone;
  }

  /**
   * Sets the session time zone that later executions use; a prepared statement re-binds under it.
   *
   * @throws IllegalArgumentException when {@code zone} is not a region ID or an offset, leaving the
   *     zone unchanged
   */
  public void setTimeZone(String zone) {
    requireOpen();
    try {
      TimeZones.resolve(zone);
    } catch (DateTimeException invalid) {
      throw new IllegalArgumentException("Invalid time zone: " + zone, invalid);
    }
    timeZone = zone;
  }

  /** The name of the result format later executions write, {@code arrow} unless changed. */
  public String resultFormat() {
    return resultFormat.name();
  }

  /**
   * Selects the registered result format named {@code name} for later executions.
   *
   * @throws IllegalArgumentException when no registered format has that name, leaving the format
   *     unchanged
   */
  public void setResultFormat(String name) {
    requireOpen();
    resultFormat = database.options().resultFormats().named(name);
  }

  /** Prepares {@code query} without parameter values. */
  public PreparedStatement prepare(String query) {
    return prepare(query, QueryParameters.empty());
  }

  /**
   * Prepares {@code query}: a single read-only statement. When {@code values} hold a value for
   * every parameter, the statement binds and plans now with them, and they become its defaults;
   * otherwise it is only parsed, and it binds and plans at its first execution with complete
   * values.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException with the
   *     stable diagnostic of a deferred operator (for example {@code LBJ-processor-hash-join}), of
   *     any earlier unsupported stage, {@code LBJ-main-multi-statement} for input holding more than
   *     one statement, or the connection's result format's diagnostic for a result column it cannot
   *     write ({@code LBJ-main-arrow-export-type} for the Arrow format)
   * @throws QueryExecutionException with {@link QueryExecutionException#CANCELLED} when the calling
   *     thread is interrupted while preparation reads pages; the interrupt status stays set
   */
  public PreparedStatement prepare(String query, QueryParameters values) {
    requireOpen();
    long statementId = database.nextStatementId();
    PreparePhaseEvent.Recorder phases = new PreparePhaseEvent.Recorder(statementId);
    PlanCache cache = database.planCache();
    RegularQuery parsed;
    try {
      phases.begin(PreparePhaseEvent.Phase.PARSE);
      parsed = cache.parsed(query);
      if (parsed == null) {
        List<Statement> statements = Parser.parseQuery(query);
        if (statements.size() != 1) {
          throw Placeholder.fail(
              MainContracts.MULTI_STATEMENT,
              "a query runs exactly one statement, got " + statements.size());
        }
        parsed = (RegularQuery) statements.getFirst();
        cache.putParsed(query, parsed);
      }
    } catch (RuntimeException | Error failure) {
      phases.end(true);
      throw failure;
    }
    ParameterValues bound = values.toParameterValues();
    for (String name : parsed.parameterNames()) {
      if (!bound.contains(name)) {
        phases.end(false);
        return new PreparedStatement(statementId, query, parsed, values, null);
      }
    }
    PreparedStatement.Planned planned = plan(statementId, query, parsed, bound, phases);
    return new PreparedStatement(statementId, query, parsed, values, planned);
  }

  /**
   * The planned form of {@code query}, parsed as {@code parsed}, for {@code values} under the
   * session zone: the plan cache's form when planner statistics collected for its bound statement
   * equal those it was optimized with, otherwise a new one bound, planned, optimized, mapped and
   * prepared for code generation, and cached. Each phase is timed on {@code phases}, which this
   * ends.
   */
  private PreparedStatement.Planned plan(
      long statementId,
      String query,
      RegularQuery parsed,
      ParameterValues values,
      PreparePhaseEvent.Recorder phases) {
    String zone = timeZone;
    PlanCache cache = database.planCache();
    try {
      ParameterSignature signature = ParameterSignature.of(parsed.parameterNames(), values);
      PreparedStatement.Planned cached = cache.planned(query, signature, zone);
      PlannerStatistics collected = null;
      if (cached != null) {
        phases.begin(PreparePhaseEvent.Phase.STATISTICS);
        collected = database.statistics().collect(cached.bound());
        if (collected.equals(cached.statistics())) {
          resultFormat.check(cached.plan().columnNames(), cached.plan().columnLogicalTypes());
          phases.end(false);
          cache.countHit();
          return cached;
        }
      }
      boolean statisticsChanged = collected != null;
      phases.begin(PreparePhaseEvent.Phase.BIND);
      BoundStatement bound;
      // List constants fold through the execution engine under a child of the database budget.
      try (ConstantExpressionEvaluator constants =
          new ConstantExpressionEvaluator(
              () ->
                  MemoryGovernor.child(
                      database.memory(),
                      MemoryPool.EXECUTION,
                      "constant folding " + statementId,
                      database.memory().queryLimitBytes(),
                      0,
                      new MemoryMetrics()))) {
        bound =
            Binder.bind(
                parsed,
                database.catalog(),
                database.functions(),
                database.tableFunctions(),
                constants,
                values,
                zone);
      }
      // Statistics a failed cache validation collected are those of this text and signature.
      PlannerStatistics statistics = collected;
      if (statistics == null) {
        phases.begin(PreparePhaseEvent.Phase.STATISTICS);
        statistics = database.statistics().collect(bound);
      }
      phases.begin(PreparePhaseEvent.Phase.PLAN);
      LogicalPlan reference = Planner.plan(bound);
      phases.begin(PreparePhaseEvent.Phase.OPTIMIZE);
      LogicalPlan plan =
          Optimizer.optimize(
                  bound,
                  reference,
                  Optional.of(statistics),
                  statistics.snapshotId(),
                  database.optimizerSequence())
              .plan();
      phases.begin(PreparePhaseEvent.Phase.MAP);
      PhysicalPlan physical = PhysicalMapper.map(plan, database.storage());
      resultFormat.check(physical.columnNames(), physical.columnLogicalTypes());
      phases.begin(PreparePhaseEvent.Phase.CODEGEN);
      StageBackend.Prepared stages = database.stageBackend().prepare(physical);
      phases.end(false);
      PreparedStatement.Planned planned =
          new PreparedStatement.Planned(
              bound.parameterSignature(),
              bound.valueDependent(),
              physical,
              stages,
              zone,
              bound,
              statistics,
              database.options().adaptivePlans() ? AdaptivePlans.split(parsed, bound) : null);
      cache.countMiss(query, statisticsChanged);
      cache.putPlanned(query, parsed, planned);
      return planned;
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
    resultFormat.check(physical.columnNames(), physical.columnLogicalTypes());
    return new PreparedStatement(
        database.nextStatementId(),
        query,
        null,
        QueryParameters.empty(),
        new PreparedStatement.Planned(
            ParameterSignature.NONE,
            false,
            physical,
            database.stageBackend().prepare(physical),
            timeZone,
            null,
            null,
            null));
  }

  /** Prepares and executes {@code query}. */
  public QueryResult query(String query) {
    return query(query, QueryParameters.empty());
  }

  /** Prepares {@code query} with {@code values} and executes it with them. */
  public QueryResult query(String query, QueryParameters values) {
    return execute(prepare(query, values));
  }

  /** Executes {@code statement} with its prepare-time parameter values. */
  public QueryResult execute(PreparedStatement statement) {
    return execute(statement, QueryParameters.empty());
  }

  /**
   * The planned form an execution with {@code values} runs: the statement's newest form when its
   * parameter signature equals the values' types and it does not depend on values, otherwise the
   * plan cache's form or a new one bound and planned with the values, published as the newest.
   *
   * @throws BinderException with native's missing-parameter message for the first parameter in
   *     source order with neither a value nor a default, and any binding or planning failure a
   *     fresh prepare with these values would raise
   */
  private PreparedStatement.Planned plannedFor(
      PreparedStatement statement, ParameterValues values) {
    PreparedStatement.Planned newest = statement.newest();
    RegularQuery parsed = statement.parsed();
    if (parsed == null) {
      return newest;
    }
    Binder.requireParameterValues(parsed, values);
    ParameterSignature signature = ParameterSignature.of(parsed.parameterNames(), values);
    if (newest != null
        && newest.signature().equals(signature)
        && !newest.valueDependent()
        && newest.timeZone().equals(timeZone)) {
      return newest;
    }
    PreparedStatement.Planned planned =
        plan(
            statement.statementId(),
            statement.query(),
            parsed,
            values,
            new PreparePhaseEvent.Recorder(statement.statementId()));
    statement.publish(planned);
    return planned;
  }

  /**
   * Executes {@code statement} with its prepare-time parameter values overridden by {@code values}
   * in a fresh read-only transaction and query scope and returns its forward-only result once the
   * first batch is ready, the stream ended, or the execution failed, bounded by the query timeout.
   * Pipelines the root depends on run on the calling thread; the root pipeline streams its batches
   * while the caller reads them. A connection runs one execution at a time, and its slot stays
   * claimed until production ended, which may be before the result was read to its end. The
   * statement's region bindings are read once, after the connection claimed the execution and
   * before the snapshot is acquired; in tiered mode that is where a statement reaching its
   * threshold compiles. A rejected concurrent call does not count as an execution.
   *
   * <p>Before anything runs, the query's governor is created as an {@code EXECUTION} child of the
   * database budget named {@code query <executionId>}, and reserves its minimum of one worker
   * credit chunk per worker, waiting up to the memory wait timeout. The result's batches are
   * reserved from the start under the {@code CLIENT_RESULTS} holder {@code result <executionId>},
   * never under the query's governor. Production's end closes the query scope, the transaction, and
   * the governor; the result holder closes once the result and every batch taken from it closed. A
   * failed or cancelled execution leaves no result holder.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException for a failure or
   *     cancellation before the first batch, with no result; a leak reported by the query scope's
   *     closure is attached to it as suppressed rather than replacing it. A query that cannot
   *     obtain its minimum memory fails with {@link QueryExecutionException#MEMORY_LIMIT} before
   *     any operator runs
   * @throws IllegalStateException if this connection is already executing a statement
   */
  public QueryResult execute(PreparedStatement statement, QueryParameters values) {
    return execute(statement, values, false);
  }

  /**
   * Executes {@code statement} with {@code values}, as {@link #execute(PreparedStatement,
   * QueryParameters)}; with {@code profile} the execution also records every operator's time in its
   * {@link QueryResult#profile() profile}, as native does under {@code PROFILE}. Without it the
   * profile's operator times are zero and no operator reads a clock per batch.
   */
  public QueryResult execute(PreparedStatement statement, QueryParameters values, boolean profile) {
    return execute(statement, values, profile, true);
  }

  /**
   * Starts {@code statement} with {@code values} and returns its result without waiting for the
   * first unit: a failure of production, including a memory denial after admission, comes from the
   * result's first take instead. Otherwise as {@link #execute(PreparedStatement, QueryParameters)}.
   */
  public QueryResult start(PreparedStatement statement, QueryParameters values) {
    return execute(statement, values, false, false);
  }

  private QueryResult execute(
      PreparedStatement statement, QueryParameters values, boolean profile, boolean awaitFirst) {
    requireOpen();
    database.requireOpen();
    ParameterValues merged = statement.defaults().overriddenBy(values).toParameterValues();
    PreparedStatement.Planned planned = plannedFor(statement, merged);
    if (planned.adaptive() != null) {
      QueryResult adaptive =
          executeAdaptive(
              statement, planned, statement.defaults().overriddenBy(values), profile, awaitFirst);
      if (adaptive != null) {
        return adaptive;
      }
    }
    return execute(statement, planned, merged, profile, awaitFirst);
  }

  /**
   * Runs {@code planned}'s one-row prefix, then the rest of the query planned again with the
   * prefix's row as parameters, and returns the rest's result with every plan version; {@code null}
   * when the row's values cannot be parameters of the items' types, after which the caller runs the
   * initial plan. The prefix runs to its end on the calling thread before the rest starts, also for
   * a call that does not wait for the first batch; each part is its own execution with its own
   * admission, memory governor and snapshot of the read-only database.
   */
  private QueryResult executeAdaptive(
      PreparedStatement statement,
      PreparedStatement.Planned planned,
      QueryParameters values,
      boolean profile,
      boolean awaitFirst) {
    AdaptivePlans.Split split = planned.adaptive();
    PreparedStatement.Derived derived =
        statement.derived(
            split,
            () ->
                new PreparedStatement.Derived(
                    split,
                    new PreparedStatement(
                        database.nextStatementId(),
                        statement.query() + "\u0000adaptive prefix",
                        split.prefix(),
                        QueryParameters.empty(),
                        null),
                    new PreparedStatement(
                        database.nextStatementId(),
                        statement.query() + "\u0000adaptive rest",
                        split.rest(),
                        QueryParameters.empty(),
                        null)));
    QueryParameters restValues;
    PhysicalPlan prefixPlan;
    QueryProfile prefixProfile;
    try (QueryResult prefix = execute(derived.prefix(), values, profile, true)) {
      prefixPlan = prefix.plan();
      ResultBatch row = null;
      long rows = 0;
      try {
        for (ResultBatch batch = prefix.next(); batch != null; batch = prefix.next()) {
          rows += batch.rowCount();
          if (row == null && batch.rowCount() > 0) {
            row = batch;
          } else {
            batch.close();
          }
        }
        if (rows != 1) {
          throw new IllegalStateException(
              "the one-row prefix of " + split.reason() + " returned " + rows + " rows");
        }
        restValues = AdaptivePlans.bind(split, row, values);
      } finally {
        if (row != null) {
          row.close();
        }
      }
      if (!prefix.awaitProductionEnded(database.options().execution().queryTimeout().toNanos())) {
        throw new IllegalStateException("the one-row prefix did not end within the query timeout");
      }
      prefixProfile = prefix.profile();
    }
    if (restValues == null) {
      return null;
    }
    QueryResult rest = execute(derived.rest(), restValues, profile, awaitFirst);
    List<QueryResult.PlanVersion> versions = new ArrayList<>();
    versions.add(new QueryResult.PlanVersion("initial plan, not run", planned.plan(), null));
    versions.add(new QueryResult.PlanVersion("runs " + split.reason(), prefixPlan, prefixProfile));
    if (rest.planVersions().isEmpty()) {
      versions.add(
          new QueryResult.PlanVersion(
              "re-planned with the values of " + split.reason(), rest.plan(), null));
    } else {
      versions.add(
          new QueryResult.PlanVersion(
              "re-planned with the values of " + split.reason() + ", not run",
              rest.planVersions().getFirst().plan(),
              null));
      versions.addAll(rest.planVersions().subList(1, rest.planVersions().size()));
    }
    rest.planVersions(versions);
    return rest;
  }

  private QueryResult execute(
      PreparedStatement statement,
      PreparedStatement.Planned planned,
      ParameterValues merged,
      boolean profile,
      boolean awaitFirst) {
    // The format may have changed since the statement was prepared; one read keeps the checked
    // format and the written one the same.
    ResultFormat format = resultFormat;
    format.check(planned.plan().columnNames(), planned.plan().columnLogicalTypes());
    ExecutionParameters parameters =
        ExpressionMapper.executionParameters(statement.parameterNames(), merged);
    if (!executing.compareAndSet(false, true)) {
      throw new IllegalStateException("connection is already executing a statement");
    }
    StreamingExecution execution;
    ResultHolder results;
    long executionId;
    try {
      QueryEvent event = PlatformSupport.JFR ? new QueryEvent() : null;
      if (event != null) {
        event.begin();
      }
      StreamingExecution.CallerTiming callerTiming =
          StreamingExecution.CallerTiming.startIfEnabled(event);
      StageBindings bindings = planned.stages().bindingsForExecution();
      executionId = database.nextExecutionId();
      QueryAdmission.Waiter waiter = new QueryAdmission.Waiter();
      admissionWaiter = waiter;
      // Pairs with close() and interrupt() as running does below: one side sees the other.
      if (closed) {
        database.cancelAdmission(waiter);
      }
      try {
        database.governorOpened(waiter);
      } finally {
        admissionWaiter = null;
      }
      MemoryGovernor governor;
      try {
        governor = admitQuery(executionId);
      } catch (RuntimeException | Error admissionFailure) {
        database.governorClosed();
        throw admissionFailure;
      }
      try {
        results = openResults(executionId);
      } catch (RuntimeException | Error openFailure) {
        governor.close();
        database.governorClosed();
        throw openFailure;
      }
      try {
        execution =
            open(
                statement,
                planned,
                parameters,
                event,
                callerTiming,
                bindings,
                executionId,
                governor,
                profile);
      } catch (RuntimeException | Error openFailure) {
        governor.close();
        database.governorClosed();
        try {
          results.release();
        } catch (RuntimeException releaseFailure) {
          openFailure.addSuppressed(releaseFailure);
        }
        throw openFailure;
      }
    } catch (RuntimeException | Error failure) {
      executing.set(false);
      throw failure;
    }
    ExecutionContext context = execution.context();
    running.set(context);
    // Pairs with close(): it writes closed and then reads running, while this writes running and
    // then reads closed, so a close racing this start is observed by at least one side.
    if (closed) {
      context.cancel();
    }
    try {
      database.executionStarted(context);
    } catch (RuntimeException closedDatabase) {
      RuntimeException failure = execution.productionEnded(closedDatabase);
      releaseQuietly(results, failure);
      throw failure;
    }
    ResultStream stream =
        new QueryProcessor(database.scheduler())
            .start(planned.plan(), context, results, format, execution);
    QueryResult result = new QueryResult(stream, results, planned.plan(), executionId);
    if (!awaitFirst) {
      return result;
    }
    try {
      stream.awaitFirst();
    } catch (RuntimeException | Error failure) {
      try {
        result.close();
      } catch (RuntimeException closeFailure) {
        if (closeFailure != failure) {
          failure.addSuppressed(closeFailure);
        }
      }
      throw failure;
    }
    return result;
  }

  /**
   * The result's {@code CLIENT_RESULTS} holder {@code result <executionId>}, limited by the
   * per-query limit, with no floor; its batches are slices of one result-stream region.
   */
  private ResultHolder openResults(long executionId) {
    MemoryGovernor resultGovernor;
    try {
      resultGovernor =
          MemoryGovernor.child(
              database.memory(),
              MemoryPool.CLIENT_RESULTS,
              "result " + executionId,
              database.memory().queryLimitBytes(),
              0,
              new MemoryMetrics(),
              SegmentLifetimeMode.RESULT_STREAM_REGION,
              null);
    } catch (RuntimeException admissionFailure) {
      throw QueryExecutionException.failed(
          admissionFailure, QueryExecutionException.NO_OPERATOR, -1);
    }
    return ResultHolder.create(resultGovernor, "query-result-" + executionId);
  }

  /** Opens the transaction and the query scope; on failure nothing stays open but the governor. */
  private StreamingExecution open(
      PreparedStatement statement,
      PreparedStatement.Planned planned,
      ExecutionParameters parameters,
      QueryEvent event,
      StreamingExecution.CallerTiming callerTiming,
      StageBindings bindings,
      long executionId,
      MemoryGovernor governor,
      boolean profile) {
    ReadOnlyTransaction transaction = ReadOnlyTransaction.open(database.beginRead());
    QueryMemoryPlan plan = null;
    try {
      MemoryScope queryScope = MemoryScope.create("query", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction,
              governor,
              queryScope,
              database.options().execution(),
              bindings,
              executionId,
              parameters);
      planned.stages().attachExecutor(context);
      plan = database.planner().openQuery(governor, executionId);
      context.useMemoryPlan(plan);
      RetainedChunks retained = statement.retainedChunks(database.retainedChunks());
      if (retained != null) {
        context.retainChunksIn(retained);
      }
      context.keepScanPredicateOrdersIn(statement.scanPredicateOrders());
      if (callerTiming != null) {
        context.timeResultWaits();
      }
      if (profile) {
        context.timeOperators();
      }
      return new StreamingExecution(
          database,
          this,
          statement,
          planned.plan(),
          event,
          callerTiming,
          transaction,
          queryScope,
          governor,
          context);
    } catch (RuntimeException | Error failure) {
      try {
        if (plan != null) {
          plan.close();
        }
        transaction.close();
      } catch (RuntimeException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  private static void releaseQuietly(ResultHolder results, RuntimeException failure) {
    try {
      results.release();
    } catch (RuntimeException releaseFailure) {
      failure.addSuppressed(releaseFailure);
    }
  }

  /** Production of {@code context} ended: the slot is free for the next execution. */
  void executionEnded(ExecutionContext context) {
    running.compareAndSet(context, null);
    executing.set(false);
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
    ExecutionOptions execution = database.options().execution();
    long floor = Math.min(limit, (long) execution.maxThreads() * Limits.WORKER_CREDIT_CHUNK_BYTES);
    ExecutionRegion.Settings region =
        execution.regionSettings() != null
            ? execution.regionSettings()
            : ExecutionRegion.Settings.defaults(limit);
    try {
      return MemoryGovernor.child(
          database.memory(),
          MemoryPool.EXECUTION,
          "query " + executionId,
          limit,
          floor,
          new MemoryMetrics(),
          execution.executionRegion()
              ? SegmentLifetimeMode.EXECUTION_REGION
              : SegmentLifetimeMode.OWNER,
          region);
    } catch (RuntimeException admissionFailure) {
      throw QueryExecutionException.failed(
          admissionFailure, QueryExecutionException.NO_OPERATOR, -1);
    }
  }

  /**
   * Cancels the running execution, or the one waiting for admission, if any; callable from any
   * thread.
   */
  public void interrupt() {
    QueryAdmission.Waiter waiter = admissionWaiter;
    if (waiter != null) {
      database.cancelAdmission(waiter);
    }
    ExecutionContext context = running.get();
    if (context != null) {
      context.cancel();
    }
  }

  /** The running execution, or {@code null}; for tests in this package. */
  ExecutionContext runningExecution() {
    return running.get();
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
