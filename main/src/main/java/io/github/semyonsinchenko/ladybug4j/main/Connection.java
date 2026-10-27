package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.CollectedTable;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProcessor;
import io.github.semyonsinchenko.ladybug4j.transaction.ReadOnlyTransaction;
import java.util.List;
import java.util.Optional;

/**
 * A session over a read-only database: prepares Cypher text through parse, bind, plan, optimize
 * with collected statistics, and physical mapping, and executes prepared statements. This is the
 * only place the optimizer and the processor meet.
 *
 * <p>Native counterpart: {@code src/include/main/connection.h}. {@link #interrupt()} cancels the
 * running execution, which then fails with the stable cancellation diagnostic.
 *
 * <p>Lifetime: one session ({@code EXECUTION_GLOBAL}); it borrows its database. Executions run one
 * at a time per connection.
 */
public final class Connection implements AutoCloseable {

  private final Database database;
  private volatile ExecutionContext running;
  private boolean closed;

  Connection(Database database) {
    this.database = database;
  }

  /**
   * Prepares {@code query}: a single read-only statement.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException with the
   *     stable diagnostic of a deferred operator (for example {@code LBJ-processor-hash-join}) or
   *     of any earlier unsupported stage
   */
  public PreparedStatement prepare(String query) {
    requireOpen();
    List<Statement> statements = Parser.parseQuery(query);
    if (statements.size() != 1) {
      throw new IllegalArgumentException(
          "prepare takes exactly one statement, got " + statements.size());
    }
    BoundStatement bound =
        Binder.bind(statements.getFirst(), database.catalog(), FunctionRegistry.builtIn());
    PlannerStatistics statistics = database.statistics().collect(bound);
    LogicalPlan plan =
        Optimizer.optimize(bound, Optional.of(statistics), statistics.snapshotId()).plan();
    PhysicalPlan physical = PhysicalMapper.map(plan, database.storage());
    return new PreparedStatement(query, physical);
  }

  /** Prepares and executes {@code query}. */
  public QueryResult query(String query) {
    return execute(prepare(query));
  }

  /**
   * Executes {@code statement} in a fresh read-only transaction and query scope, both closed before
   * returning; the result owns its rows until closed.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException for a failure or
   *     cancellation, with no partial result
   */
  public QueryResult execute(PreparedStatement statement) {
    requireOpen();
    database.requireOpen();
    MemoryGovernor governor =
        new MemoryGovernor(database.options().queryMemoryLimitBytes(), new MemoryMetrics());
    try (ReadOnlyTransaction transaction = ReadOnlyTransaction.open(database.file())) {
      MemoryScope queryScope = MemoryScope.create("query", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction, governor, queryScope, database.options().execution());
      running = context;
      CollectedTable rows;
      try {
        rows = new QueryProcessor(database.scheduler()).execute(statement.plan(), context);
      } finally {
        running = null;
        queryScope.close();
      }
      return new QueryResult(rows, context.profile(), statement.plan());
    }
  }

  /** Cancels the running execution, if any; callable from any thread. */
  public void interrupt() {
    ExecutionContext context = running;
    if (context != null) {
      context.cancel();
    }
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("connection is closed");
    }
  }

  /** Closes the session; the database stays open. Idempotent. */
  @Override
  public void close() {
    interrupt();
    closed = true;
  }
}
