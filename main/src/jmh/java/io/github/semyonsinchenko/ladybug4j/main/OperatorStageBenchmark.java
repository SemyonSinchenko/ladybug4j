package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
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
 * Change 136 task 8.1: one whole single-worker execution per operation of one query per operator
 * family on {@code benchmark-small-db}, in the interpreted and eager code generation modes, so the
 * generated hash, aggregate and top-k stages are measured against the interpreted operators on the
 * same plan: a grouped aggregate with fused arguments, a {@code DISTINCT}, an ungrouped aggregate,
 * a top-k and a hash join with a grouped count. The GC profiler reports B/op. The gate (design D10)
 * reads it next to the query cells; a smoke run is not a benchmark conclusion.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class OperatorStageBenchmark {

  private static final Map<String, String> QUERIES =
      Map.of(
          "group",
          "MATCH (c:Comment) RETURN c.length % 97, count(*), sum(c.length * 3), max(c.length + 1)",
          "distinct",
          "MATCH (c:Comment) RETURN DISTINCT c.browserUsed, c.length % 31",
          "simple",
          "MATCH (c:Comment) RETURN count(*), sum(c.length * 2), min(c.length)",
          "topk",
          "MATCH (c:Comment) RETURN c.ID ORDER BY c.length DESC, c.ID LIMIT 20",
          "join",
          "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) RETURN p.gender, count(*)");

  @Param({"group", "distinct", "simple", "topk", "join"})
  public String family;

  @Param({"interpreted", "eager"})
  public String mode;

  private Database database;
  private Connection connection;
  private PreparedStatement statement;

  @Setup(Level.Trial)
  public void open() {
    ExecutionOptions execution =
        new ExecutionOptions(1, Duration.ofMinutes(1), Duration.ofSeconds(30));
    CodegenOptions codegen =
        CodegenOptions.defaults()
            .withMode(
                mode.equals("eager") ? CodegenOptions.Mode.EAGER : CodegenOptions.Mode.INTERPRETED);
    database =
        Database.open(
            fixture("fixtures/native-v49/optimizer/benchmark-small-db"),
            DatabaseOptions.defaults().withExecution(execution).withCodegen(codegen));
    connection = database.connect();
    statement = connection.prepare(QUERIES.get(family));
  }

  @TearDown(Level.Trial)
  public void close() {
    connection.close();
    database.close();
  }

  @Benchmark
  public long operator() {
    long rows = 0;
    try (QueryResult result = connection.execute(statement)) {
      for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
        rows += batch.rowCount();
        batch.close();
      }
    }
    return rows;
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
