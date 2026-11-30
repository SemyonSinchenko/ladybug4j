package io.github.semyonsinchenko.ladybug4j.main.list;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The RESULT copies of the {@link ListCodegenModesTest} queries, read from the query JFR event of
 * {@code Connection} over the native benchmark-small database: every tier reports the same copies.
 */
@Timeout(180)
class ListCopiesQueryEventTest {

  private static Database open(CodegenOptions.Mode mode) {
    return Database.open(
        NativeFixtures.path("optimizer/benchmark-small-db"),
        DatabaseOptions.defaults()
            .withCodegen(
                CodegenOptions.defaults()
                    .withMode(mode)
                    .withAdaptiveTimeBudget(java.time.Duration.ZERO)));
  }

  private static List<String> rows(Connection connection, String query) {
    try (QueryResults.Rows rows = QueryResults.materialize(connection.query(query))) {
      List<String> rendered = new ArrayList<>();
      for (Object[] row : rows.rows()) {
        rendered.add(Arrays.deepToString(row));
      }
      rendered.sort(null);
      return rendered;
    }
  }

  @TempDir Path scratch;

  /** The RESULT copied bytes the query event of each query reports, in query order. */
  private List<Long> resultCopies(CodegenOptions.Mode mode) throws Exception {
    Path settings = BinderFixtures.repositoryRoot().resolve("benchmark/perf/ladybug4j.jfc");
    List<Long> copies = new ArrayList<>();
    try (Database database = open(mode);
        Connection connection = database.connect()) {
      for (String query : ListCodegenModesTest.QUERIES) {
        Path dump = Files.createTempFile(scratch, "copies", ".jfr");
        try (Recording recording = new Recording(Configuration.create(settings))) {
          recording.start();
          rows(connection, query);
          recording.stop();
          recording.dump(dump);
        }
        long copied = 0;
        int events = 0;
        for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
          if (event.getEventType().getName().equals("ladybug4j.Query")) {
            copied += event.getLong("copiedResultBytes");
            events++;
          }
        }
        assertEquals(1, events, query);
        copies.add(copied);
      }
    }
    return copies;
  }

  @Test
  void everyTierReportsTheSameListCopies() throws Exception {
    List<Long> interpreted = resultCopies(CodegenOptions.Mode.INTERPRETED);
    // The list queries move elements, so each reports RESULT copies beyond the collector's.
    assertTrue(interpreted.stream().allMatch(c -> c > 0), interpreted.toString());
    assertEquals(interpreted, resultCopies(CodegenOptions.Mode.EAGER));
    assertEquals(interpreted, resultCopies(CodegenOptions.Mode.ADAPTIVE));
  }
}
