import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * The image driver of change 150-0 (design D4 and question Q2), from the AOT spike: opens the
 * database with the default options (interpreted code generation, as many workers as CPUs the
 * process may use), then per query file prepares once, runs one cold execution and {@code runs}
 * warm ones, each drained to the end. Usage: {@code AotDriver <database> <runs> <query file>...}.
 *
 * <p>The same class runs as a GraalVM native image and on a JVM, so both sides of the Q2
 * comparison execute identical code. It prints one {@code open_ms} line, then one line per query:
 * {@code <file> rows=<n> prepare_ms <t> first_ms <t> warm_median_ms <t> warm_min_ms <t>}; {@code
 * campaign150.py} parses these lines. The driver checks row counts only, not checksums; the
 * campaign compares the rows with a native cell of the same queries.
 *
 * <p>Compiled on the session host with {@code javac} against the distributable jar; it is not part
 * of any Gradle source set.
 */
public class AotDriver {
  public static void main(String[] args) throws Exception {
    long started = System.nanoTime();
    Path database = Path.of(args[0]);
    int runs = Integer.parseInt(args[1]);
    try (Database opened = Database.open(database);
        Connection connection = opened.connect()) {
      long open = System.nanoTime();
      System.out.printf("open_ms %.3f%n", (open - started) / 1e6);
      for (int i = 2; i < args.length; i++) {
        String query = Files.readString(Path.of(args[i]));
        long prepareStart = System.nanoTime();
        PreparedStatement statement = connection.prepare(query);
        long prepared = System.nanoTime();
        long rows = drain(connection, statement);
        long first = System.nanoTime();
        long[] warm = new long[runs];
        for (int run = 0; run < runs; run++) {
          long runStart = System.nanoTime();
          drain(connection, statement);
          warm[run] = System.nanoTime() - runStart;
        }
        Arrays.sort(warm);
        System.out.printf(
            "%s rows=%d prepare_ms %.3f first_ms %.3f warm_median_ms %.3f warm_min_ms %.3f%n",
            Path.of(args[i]).getFileName(),
            rows,
            (prepared - prepareStart) / 1e6,
            (first - prepared) / 1e6,
            runs > 0 ? warm[runs / 2] / 1e6 : 0,
            runs > 0 ? warm[0] / 1e6 : 0);
      }
    }
  }

  private static long drain(Connection connection, PreparedStatement statement) throws Exception {
    long rows = 0;
    try (QueryResult result = connection.execute(statement)) {
      while (true) {
        var batch = result.next();
        if (batch == null) {
          return rows;
        }
        rows += batch.rowCount();
        batch.close();
      }
    }
  }
}
