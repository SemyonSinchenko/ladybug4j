package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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
 * Stage-19 smoke case: one whole execution of a prepared scan, extend, and result-collector plan
 * ({@code MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID}) on the optimizer fixture database
 * {@code benchmark-small-db} per operation, with one or four workers. Each operation includes the
 * per-execution transaction, shared states, worker result sets, and result transfer; the GC
 * profiler reports B/op. A smoke measurement, not a benchmark conclusion.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class PipelineBenchmark {

  @Param({"1", "4"})
  public int threads;

  private Database database;
  private Connection connection;
  private PreparedStatement statement;

  @Setup(Level.Trial)
  public void open() {
    database =
        Database.open(
            fixture(),
            DatabaseOptions.defaults()
                .withExecution(
                    new ExecutionOptions(threads, Duration.ofMinutes(1), Duration.ofSeconds(30))));
    connection = database.connect();
    statement = connection.prepare("MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID");
  }

  @TearDown(Level.Trial)
  public void close() {
    connection.close();
    database.close();
  }

  @Benchmark
  public long scanExtendResult() {
    long rows = 0;
    try (QueryResult result = connection.execute(statement)) {
      for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
        rows += batch.rowCount();
        batch.close();
      }
    }
    return rows;
  }

  private static Path fixture() {
    Path dir = Path.of("").toAbsolutePath();
    while (dir != null && !Files.isDirectory(dir.resolve("fixtures/native-v49/optimizer"))) {
      dir = dir.getParent();
    }
    if (dir == null) {
      throw new IllegalStateException("cannot locate fixtures/native-v49/optimizer");
    }
    return dir.resolve("fixtures/native-v49/optimizer/benchmark-small-db");
  }
}
