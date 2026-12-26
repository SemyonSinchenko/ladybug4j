package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import io.github.semyonsinchenko.ladybug4j.processor.ConstantExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Smoke case: one whole single-worker execution per operation of benchmark query 9 on {@code
 * benchmark-small-db}, whose neighbour-property join probes an unflat key against a unique filtered
 * place scan, with the direct-address table allowed or disabled and with its semi maskers kept or
 * removed (SIP-free plans keep the same joins). The GC profiler reports B/op. A smoke measurement,
 * not a benchmark conclusion.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class HashJoinBenchmark {

  @Param({"direct", "chained"})
  public String variant;

  @Param({"true", "false"})
  public boolean sip;

  private Database database;
  private Connection connection;
  private PreparedStatement statement;

  @Setup(Level.Trial)
  public void open() {
    ExecutionOptions execution =
        new ExecutionOptions(1, Duration.ofMinutes(1), Duration.ofSeconds(30))
            .withDirectJoin(variant.equals("direct"));
    database =
        Database.open(
            fixture("fixtures/native-v49/optimizer/benchmark-small-db"),
            DatabaseOptions.defaults().withExecution(execution));
    connection = database.connect();
    String query = query();
    BoundStatement bound =
        Binder.bind(
            Parser.parseQuery(query).getFirst(),
            database.catalog(),
            FunctionRegistry.builtIn(),
            new ConstantExpressionEvaluator(
                () -> new MemoryGovernor(1L << 30, new MemoryMetrics())));
    PlannerStatistics statistics = database.statistics().collect(bound);
    LogicalPlan plan =
        Optimizer.optimize(bound, Optional.of(statistics), statistics.snapshotId()).plan();
    List<String> names = new ArrayList<>();
    List<BoundExpression> outputs = new ArrayList<>();
    for (BoundStatementResult.Column column : plan.result().columns()) {
      names.add(column.name());
      outputs.add(column.expression());
    }
    LogicalOperator root = sip ? plan.root() : strip(plan.root());
    PhysicalPlan physical = PhysicalMapper.map(root, names, outputs, database.storage());
    statement = connection.prepare(query, physical);
  }

  @TearDown(Level.Trial)
  public void close() {
    connection.close();
    database.close();
  }

  @Benchmark
  public long query9() {
    long rows = 0;
    try (QueryResult result = connection.execute(statement)) {
      for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
        rows += batch.rowCount();
        batch.close();
      }
    }
    return rows;
  }

  /** {@code operator} without semi maskers and with every join's SIP fields cleared. */
  private static LogicalOperator strip(LogicalOperator operator) {
    if (operator instanceof LogicalOperator.SemiMasker masker) {
      return strip(masker.child());
    }
    if (operator instanceof LogicalOperator.HashJoin join) {
      return new LogicalOperator.HashJoin(
          join.joinNodeIds(),
          join.joinType(),
          SipInfo.NONE,
          strip(join.probe()),
          strip(join.build()),
          join.alternatives(),
          null);
    }
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : operator.children()) {
      children.add(strip(child));
    }
    return operator.withChildren(children);
  }

  private static String query() {
    try {
      return Files.readString(fixture("benchmark/harness/workload/queries/q09.cypher"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Path fixture(String relative) {
    Path dir = Path.of("").toAbsolutePath();
    while (dir != null && !Files.exists(dir.resolve(relative))) {
      dir = dir.getParent();
    }
    if (dir == null) {
      throw new IllegalStateException("cannot locate " + relative);
    }
    return dir.resolve(relative);
  }
}
