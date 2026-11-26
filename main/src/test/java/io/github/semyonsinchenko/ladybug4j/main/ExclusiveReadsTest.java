package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Change 131.1: with {@code exclusiveReads} a query holds a read lock on the data file while it
 * runs; without it no lock is taken. Either way the query validates the checkpoint fingerprint
 * once, at snapshot acquisition, and the results are the same.
 */
class ExclusiveReadsTest {

  private static final String QUERY =
      "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.gender, count(*)";

  @TempDir Path directory;

  @Test
  void aQueryLocksOnlyWhileItRunsAndValidatesOnceEitherWay() throws IOException {
    Path db = directory.resolve("db");
    Files.copy(NativeFixtures.benchmarkDatabase(), db, StandardCopyOption.REPLACE_EXISTING);
    List<Object> plain = run(db, false);
    List<Object> exclusive = run(db, true);
    assertEquals(plain.get(0), exclusive.get(0), "the same rows");
    assertEquals(1L, plain.get(1), "acquisition only");
    assertEquals(1L, exclusive.get(1), "acquisition only");
    assertEquals(List.of(), locks(db), "no lock is left after the queries");
  }

  /** The rows and the fingerprint validations of one execution, and no lock left after it. */
  private List<Object> run(Path db, boolean exclusiveReads) throws IOException {
    try (Database database =
            Database.open(db, DatabaseOptions.defaults().withExclusiveReads(exclusiveReads));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(QUERY);
      try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
        long validations = 0;
        for (var pipeline : statement.plan().pipelines()) {
          for (var operator : pipeline.operators()) {
            validations +=
                result.profile().get(QueryProfile.Metric.FINGERPRINT_VALIDATIONS, operator.id());
          }
        }
        List<String> rows = new ArrayList<>();
        for (Object[] row : result.rows()) {
          rows.add(java.util.Arrays.toString(row));
        }
        rows.sort(null);
        assertEquals(List.of(), locks(db), "no lock once the query ended");
        return List.of(rows, validations);
      }
    }
  }

  private static List<String> locks(Path db) throws IOException {
    Object inode = Files.getAttribute(db, "unix:ino");
    long pid = ProcessHandle.current().pid();
    List<String> types = new ArrayList<>();
    for (String line : Files.readAllLines(Path.of("/proc/locks"))) {
      String[] fields = line.trim().split("\\s+");
      int shift = fields.length > 1 && fields[1].equals("->") ? 1 : 0;
      if (fields.length >= 6 + shift
          && fields[4 + shift].equals(Long.toString(pid))
          && fields[5 + shift].endsWith(":" + inode)) {
        types.add(fields[3 + shift]);
      }
    }
    return types;
  }
}
