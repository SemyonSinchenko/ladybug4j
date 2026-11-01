package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.io.IOException;
import java.io.UncheckedIOException;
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
 * Change 43 smoke case (design D12): one whole single-worker execution per operation on {@code
 * benchmark-small-db} of benchmark query 12, an ungrouped {@code COUNT(DISTINCT)} over a join, and
 * of {@code MATCH (p:Person) RETURN p.gender, COUNT(*)}, a grouped count through the hash aggregate
 * and its partition-wise result scan. The GC profiler reports B/op. A smoke measurement, not a
 * benchmark conclusion.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class AggregateBenchmark {

  private static final String GROUPED_COUNT = "MATCH (p:Person) RETURN p.gender, COUNT(*)";

  @Param({"q12", "groupedCount"})
  public String query;

  private Database database;
  private Connection connection;
  private PreparedStatement statement;

  @Setup(Level.Trial)
  public void open() {
    ExecutionOptions execution =
        new ExecutionOptions(1, Duration.ofMinutes(1), Duration.ofSeconds(30));
    database =
        Database.open(
            fixture("fixtures/native-v49/optimizer/benchmark-small-db"),
            DatabaseOptions.defaults().withExecution(execution));
    connection = database.connect();
    statement = connection.prepare(query.equals("q12") ? q12() : GROUPED_COUNT);
  }

  @TearDown(Level.Trial)
  public void close() {
    connection.close();
    database.close();
  }

  @Benchmark
  public long aggregate() {
    long rows = 0;
    try (QueryResult result = connection.execute(statement)) {
      for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
        rows += batch.rowCount();
        batch.close();
      }
    }
    return rows;
  }

  private static String q12() {
    try {
      return Files.readString(fixture("benchmark/harness/workload/queries/q12.cypher"));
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
