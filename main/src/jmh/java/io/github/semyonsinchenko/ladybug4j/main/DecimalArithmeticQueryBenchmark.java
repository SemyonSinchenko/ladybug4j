package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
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
 * One whole single-worker execution per operation of a decimal aggregate over every {@code Comment}
 * of {@code benchmark-small-db}, in the interpreted and eager code generation modes: {@code
 * divide}, a {@code DECIMAL(18, 2)} quotient typed {@code DECIMAL(38, 20)}, about half of them
 * negative; {@code modulo}, a remainder of a {@code DECIMAL(38, 10)} by a {@code DECIMAL(18, 2)},
 * typed {@code DECIMAL(26, 10)}; {@code control}, the same casts and sum without the operation.
 * Both operations produce a two-word result per row. A smoke run is not a benchmark conclusion.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class DecimalArithmeticQueryBenchmark {

  private static final Map<String, String> QUERIES =
      Map.of(
          "divide",
          "MATCH (c:Comment) RETURN sum(CAST(c.length - 50 AS DECIMAL(18, 2))"
              + " / CAST(c.length % 97 + 1 AS DECIMAL(18, 2)))",
          "modulo",
          "MATCH (c:Comment) RETURN sum(CAST(c.length - 50 AS DECIMAL(38, 10))"
              + " % CAST(c.length % 97 + 1 AS DECIMAL(18, 2)))",
          "control",
          "MATCH (c:Comment) RETURN sum(CAST(c.length - 50 AS DECIMAL(38, 10))"
              + " + CAST(c.length % 97 + 1 AS DECIMAL(18, 2)))");

  @Param({"divide", "modulo", "control"})
  public String operation;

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
    statement = connection.prepare(QUERIES.get(operation));
  }

  @TearDown(Level.Trial)
  public void close() {
    connection.close();
    database.close();
  }

  @Benchmark
  public long query() {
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
