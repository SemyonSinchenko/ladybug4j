package io.github.semyonsinchenko.ladybug4j.main;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * The cost of preparing a query: one operation is one {@code Connection.prepare} of the query text
 * with the plan cache off, so every operation parses, binds, plans, optimizes, maps and prepares
 * its stages. The GC profiler's B/op is the heap allocated per preparation.
 *
 * <p>The database is the one {@code make ldbc-dataset} builds, at {@code
 * .build-cache/datasets/ldbc-snb-sf0.1/db} under the repository root, and queries come from {@code
 * benchmark/harness/workload/queries/<name>.cypher}. {@code -Dladybug4j.prepareDb=<path>} and
 * {@code -Dladybug4j.prepareQueries=<dir>} point at another database and a directory of query texts
 * without parameters; {@code -p query=} names any file of that directory without its suffix. The
 * default set covers a one-clause lookup (q07), wide joins (q10, q24) and multi-clause queries
 * (q17, q28).
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class PrepareBenchmark {

  @Param({"q07", "q10", "q17", "q24", "q28"})
  public String query;

  private Database database;
  private Connection connection;
  private String cypher;

  @Setup(Level.Trial)
  public void open() throws IOException {
    Path root = repositoryRoot();
    Path db =
        Path.of(
            System.getProperty(
                "ladybug4j.prepareDb",
                root.resolve(".build-cache/datasets/ldbc-snb-sf0.1/db").toString()));
    if (!Files.isRegularFile(db)) {
      throw new IllegalStateException("no database at " + db + "; build it with make ldbc-dataset");
    }
    Path queries =
        Path.of(
            System.getProperty(
                "ladybug4j.prepareQueries",
                root.resolve("benchmark/harness/workload/queries").toString()));
    cypher = Files.readString(queries.resolve(query + ".cypher"));
    database = Database.open(db, DatabaseOptions.defaults().withPlanCacheEntries(0));
    connection = database.connect();
  }

  @TearDown(Level.Trial)
  public void close() {
    connection.close();
    database.close();
  }

  @Benchmark
  public PreparedStatement prepare() {
    return connection.prepare(cypher);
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
