package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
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
 * The per-execution cost of LDBC regression queries: one operation is one execution of an already
 * prepared statement, drained to the end and every batch closed, as in a long-lived server that
 * serves the same query again. Planning is outside the operation. The GC profiler's B/op is the
 * heap allocated per execution.
 *
 * <p>The database is the one {@code make ldbc-dataset} builds, at {@code
 * .build-cache/datasets/ldbc-snb-sf0.1/db} under the repository root, or {@code
 * -Dladybug4j.ldbcDb=<path>}; a missing database fails the trial. Queries come from {@code
 * benchmark/harness/workload/queries/<name>.cypher}. The set covers the profiles behind changes
 * 104-1 to 104-3: string-column scans (q01, q09, q17, q26), sparse dictionary offsets (q20), and
 * per-execution state and native-buffer churn (q03, q08). {@code -p query=} accepts any of the 30
 * regression query names, {@code -p mode=} any code generation mode, and the database property any
 * pinned LDBC scale.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class LdbcExecutionBenchmark {

  @Param({"q01", "q03", "q08", "q09", "q17", "q20", "q26"})
  public String query;

  @Param({"1"})
  public int threads;

  @Param({"interpreted"})
  public String mode;

  /** Whether the execution governor uses one region (the default) or an arena per owner. */
  @Param({"true"})
  public boolean region;

  private Database database;
  private Connection connection;
  private PreparedStatement statement;

  @Setup(Level.Trial)
  public void open() throws IOException {
    Path root = repositoryRoot();
    Path db =
        Path.of(
            System.getProperty(
                "ladybug4j.ldbcDb",
                root.resolve(".build-cache/datasets/ldbc-snb-sf0.1/db").toString()));
    if (!Files.isRegularFile(db)) {
      throw new IllegalStateException(
          "no LDBC database at " + db + "; build it with make ldbc-dataset");
    }
    String cypher =
        Files.readString(root.resolve("benchmark/harness/workload/queries/" + query + ".cypher"));
    ExecutionOptions execution =
        new ExecutionOptions(threads, Duration.ofMinutes(1), Duration.ofSeconds(30));
    if (!region) {
      execution = execution.withExecutionRegion(false);
    }
    database =
        Database.open(
            db,
            DatabaseOptions.defaults()
                .withExecution(execution)
                .withCodegen(
                    CodegenOptions.defaults()
                        .withMode(CodegenOptions.Mode.valueOf(mode.toUpperCase(Locale.ROOT)))));
    connection = database.connect();
    statement = connection.prepare(cypher);
  }

  @TearDown(Level.Trial)
  public void close() {
    connection.close();
    database.close();
  }

  @Benchmark
  public long execute() {
    long rows = 0;
    try (QueryResult result = connection.execute(statement)) {
      for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
        rows += batch.rowCount();
        batch.close();
      }
    }
    return rows;
  }

  private static Path repositoryRoot() {
    Path dir = Path.of("").toAbsolutePath();
    while (dir != null && !Files.isDirectory(dir.resolve("benchmark/harness/workload/queries"))) {
      dir = dir.getParent();
    }
    if (dir == null) {
      throw new UncheckedIOException(new IOException("cannot locate the repository root"));
    }
    return dir;
  }
}
