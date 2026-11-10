package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.util.List;
import java.util.Optional;

/**
 * One Cypher read over {@link InMemoryStorage}, through the stages {@code Connection.prepare}
 * chains: parse, bind, plan, optimize with the given statistics, map, and interpreted execution.
 * Code-generation preparation and Arrow export are skipped; they have their own native-backed
 * tests, and a drift test keeps this chain equal to {@code Connection} on one query.
 */
public final class InMemoryQueries {

  private InMemoryQueries() {}

  /** The physical plan of {@code cypher}, mapped over the in-memory view. */
  public static PhysicalPlan map(
      InMemoryStorage storage, PlannerStatistics statistics, String cypher) {
    return map(storage, statistics, cypher, ParameterValues.empty());
  }

  /** The physical plan of {@code cypher} bound with the parameter values {@code values}. */
  public static PhysicalPlan map(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values) {
    List<Statement> statements = Parser.parseQuery(cypher);
    if (statements.size() != 1) {
      throw new IllegalArgumentException("one statement, got " + statements.size());
    }
    BoundStatement bound =
        Binder.bind(
            statements.getFirst(),
            storage.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator(),
            values);
    LogicalPlan reference = Planner.plan(bound);
    LogicalPlan plan =
        Optimizer.optimize(bound, reference, Optional.of(statistics), statistics.snapshotId())
            .plan();
    return PhysicalMapper.map(plan, storage.view());
  }

  /** Executes {@code cypher} with one worker and returns its rows as Java values. */
  public static List<List<Object>> execute(
      InMemoryStorage storage, PlannerStatistics statistics, String cypher) {
    return execute(storage, map(storage, statistics, cypher), ExecutionOptions.withThreads(1));
  }

  /** Executes {@code plan} and returns its rows, in the value forms of {@link PipelineFixture}. */
  public static List<List<Object>> execute(
      InMemoryStorage storage, PhysicalPlan plan, ExecutionOptions options) {
    return execute(storage, plan, options, profile -> {});
  }

  /**
   * {@link #execute(InMemoryStorage, PhysicalPlan, ExecutionOptions)}, handing over the profile.
   */
  public static List<List<Object>> execute(
      InMemoryStorage storage,
      PhysicalPlan plan,
      ExecutionOptions options,
      java.util.function.Consumer<QueryProfile> profile) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads());
        Transaction transaction = storage.transaction()) {
      MemoryScope scope = MemoryScope.create("in-memory query", ScopeRole.QUERY);
      ExecutionContext context = ExecutionContext.create(transaction, governor, scope, options);
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
      } finally {
        scope.close();
      }
      try (table) {
        profile.accept(context.profile());
        return PipelineFixture.rows(table);
      }
    } finally {
      governor.close();
    }
  }
}
