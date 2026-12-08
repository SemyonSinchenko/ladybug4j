package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One Cypher read over {@link InMemoryStorage}, through the stages {@code Connection.prepare}
 * chains: parse, bind, plan, optimize with the given statistics, map, code-generation preparation
 * in a given mode, and execution. Arrow export is skipped; it has its own native-backed tests. A
 * drift test keeps this chain equal to {@code Connection} on one query in every mode.
 */
public final class InMemoryQueries {

  private InMemoryQueries() {}

  /** The default sequence with the opt-in rule {@code GeneratedTopK}: top-k sinks get a stage. */
  public static PassSequence generatedTopK() {
    return io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules.of(
            List.of("GeneratedTopK"), List.of())
        .sequence();
  }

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
    return map(storage, statistics, cypher, values, "UTC");
  }

  /**
   * The physical plan of {@code cypher} bound with {@code values} in the session zone {@code zone}.
   */
  public static PhysicalPlan map(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values,
      String zone) {
    return map(storage, statistics, cypher, values, zone, PassSequence.nativeOrder());
  }

  /**
   * {@link #map(InMemoryStorage, PlannerStatistics, String, ParameterValues, String)} optimized
   * with {@code sequence}, such as a database's configured sequence.
   */
  public static PhysicalPlan map(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values,
      String zone,
      PassSequence sequence) {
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
            values,
            zone);
    LogicalPlan reference = Planner.plan(bound);
    LogicalPlan plan =
        Optimizer.optimize(
                bound, reference, Optional.of(statistics), statistics.snapshotId(), sequence)
            .plan();
    return PhysicalMapper.map(plan, storage.view());
  }

  /**
   * One execution's rows, each region's code generation status by its first operator ID after the
   * execution, the profile, whose generated and interpreted batch counts show which stages ran, the
   * mapped plan (its column names and types), and the code generation report of {@code
   * PreparedStatement.explainCodegen}.
   */
  public record Outcome(
      List<List<Object>> rows,
      Map<Integer, String> codegenStatus,
      QueryProfile profile,
      PhysicalPlan plan,
      String codegenReport) {}

  /**
   * Executes {@code cypher} with {@code options}, its stages prepared under {@code codegen} as
   * {@code Connection.prepare} does; an adaptive statement attaches its compile executor as {@code
   * Connection.execute} does.
   */
  public static Outcome execute(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ExecutionOptions options,
      CodegenOptions codegen) {
    return executeRepeatedly(
            storage, statistics, cypher, ParameterValues.empty(), options, codegen, 1)
        .getFirst();
  }

  /**
   * {@link #execute(InMemoryStorage, PlannerStatistics, String, ExecutionOptions, CodegenOptions)}
   * optimized with {@code sequence}.
   */
  public static Outcome execute(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ExecutionOptions options,
      CodegenOptions codegen,
      PassSequence sequence) {
    PhysicalPlan plan = map(storage, statistics, cypher, ParameterValues.empty(), "UTC", sequence);
    CodegenBackend backend = new CodegenBackend(codegen);
    Prepared statement;
    try {
      statement =
          new Prepared(storage, plan, ExecutionParameters.NONE, backend, backend.prepare(plan));
    } catch (RuntimeException | Error failure) {
      PipelineFixture.closeBackend(backend);
      throw failure;
    }
    try (statement) {
      return statement.execute(options);
    }
  }

  /**
   * Executes {@code cypher}, bound with {@code values}, {@code runs} times in a row over one
   * prepared statement, as repeated {@code Connection.execute} calls of one {@code
   * PreparedStatement} do: an adaptive or tiered statement counts its batches across the runs.
   */
  public static List<Outcome> executeRepeatedly(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values,
      ExecutionOptions options,
      CodegenOptions codegen,
      int runs) {
    return executeRepeatedly(storage, statistics, cypher, values, "UTC", options, codegen, runs);
  }

  /**
   * {@link #executeRepeatedly}, bound in the session zone {@code zone} as {@code Connection} binds.
   */
  public static List<Outcome> executeRepeatedly(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values,
      String zone,
      ExecutionOptions options,
      CodegenOptions codegen,
      int runs) {
    try (Prepared statement = prepare(storage, statistics, cypher, values, zone, codegen)) {
      List<Outcome> outcomes = new java.util.ArrayList<>();
      for (int run = 0; run < runs; run++) {
        outcomes.add(statement.execute(options));
      }
      return outcomes;
    }
  }

  /**
   * Prepares {@code cypher} as {@code Connection.prepare} does, with its own code generation
   * backend: the statement executes any number of times, and a test may wait for an adaptive
   * compile between executions. Closing it closes the backend.
   */
  public static Prepared prepare(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values,
      String zone,
      CodegenOptions codegen) {
    PhysicalPlan plan = map(storage, statistics, cypher, values, zone);
    ExecutionParameters parameters =
        ExpressionMapper.executionParameters(
            ((RegularQuery) Parser.parseQuery(cypher).getFirst()).parameterNames(), values);
    CodegenBackend backend = new CodegenBackend(codegen);
    try {
      return new Prepared(storage, plan, parameters, backend, backend.prepare(plan));
    } catch (RuntimeException | Error failure) {
      PipelineFixture.closeBackend(backend);
      throw failure;
    }
  }

  /** {@link #prepare} without parameters in the UTC session zone. */
  public static Prepared prepare(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      CodegenOptions codegen) {
    return prepare(storage, statistics, cypher, ParameterValues.empty(), "UTC", codegen);
  }

  /** One prepared in-memory statement and the code generation backend its stages belong to. */
  public static final class Prepared implements AutoCloseable {
    private final InMemoryStorage storage;
    private final PhysicalPlan plan;
    private final ExecutionParameters parameters;
    private final CodegenBackend backend;
    private final StatementStages stages;

    private Prepared(
        InMemoryStorage storage,
        PhysicalPlan plan,
        ExecutionParameters parameters,
        CodegenBackend backend,
        StatementStages stages) {
      this.storage = storage;
      this.plan = plan;
      this.parameters = parameters;
      this.backend = backend;
      this.stages = stages;
    }

    public PhysicalPlan plan() {
      return plan;
    }

    /** Each region's current status, as {@code PreparedStatement.codegenStatus} reports it. */
    public Map<Integer, String> codegenStatus() {
      return stages.regionStatus();
    }

    /** The current report, as {@code PreparedStatement.explainCodegen} returns it. */
    public String codegenReport() {
      return stages.explain();
    }

    /** One execution with {@code options}. */
    public Outcome execute(ExecutionOptions options) {
      QueryProfile[] profile = new QueryProfile[1];
      List<List<Object>> rows =
          InMemoryQueries.execute(
              storage, plan, options, stages, parameters, done -> profile[0] = done);
      return new Outcome(rows, stages.regionStatus(), profile[0], plan, stages.explain());
    }

    @Override
    public void close() {
      PipelineFixture.closeBackend(backend);
    }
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
    return execute(storage, plan, options, null, ExecutionParameters.NONE, profile);
  }

  /**
   * {@link #execute(InMemoryStorage, PhysicalPlan, ExecutionOptions, java.util.function.Consumer)}
   * under a query memory limit of {@code limitBytes}.
   */
  public static List<List<Object>> executeWithLimit(
      InMemoryStorage storage,
      PhysicalPlan plan,
      ExecutionOptions options,
      long limitBytes,
      java.util.function.Consumer<QueryProfile> profile) {
    return execute(storage, plan, options, null, ExecutionParameters.NONE, profile, limitBytes);
  }

  private static List<List<Object>> execute(
      InMemoryStorage storage,
      PhysicalPlan plan,
      ExecutionOptions options,
      StatementStages stages,
      ExecutionParameters parameters,
      java.util.function.Consumer<QueryProfile> profile) {
    return execute(storage, plan, options, stages, parameters, profile, 1L << 30);
  }

  private static List<List<Object>> execute(
      InMemoryStorage storage,
      PhysicalPlan plan,
      ExecutionOptions options,
      StatementStages stages,
      ExecutionParameters parameters,
      java.util.function.Consumer<QueryProfile> profile,
      long limitBytes) {
    MemoryGovernor governor = new MemoryGovernor(limitBytes, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads());
        Transaction transaction = storage.transaction()) {
      MemoryScope scope = MemoryScope.create("in-memory query", ScopeRole.QUERY);
      StageBindings bindings = stages == null ? StageBindings.NONE : stages.bindingsForExecution();
      ExecutionContext context =
          ExecutionContext.create(transaction, governor, scope, options, bindings, 0, parameters);
      if (stages != null) {
        stages.attachExecutor(context);
      }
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
