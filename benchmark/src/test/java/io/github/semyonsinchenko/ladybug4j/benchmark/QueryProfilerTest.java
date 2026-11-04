package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The single-query profiler in process over the committed {@code benchmark-small-db} fixture: the
 * summary agrees with the execution profile, reports every prepare phase, allocation, and GC, and
 * argument and query failures write nothing.
 */
@Timeout(120)
class QueryProfilerTest {

  private static final String SCAN_EXTEND =
      "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID";

  @TempDir Path perfDir;

  private static Path root() {
    return Path.of(System.getProperty("ladybug4j.rootDir"));
  }

  private static Path database() {
    return root().resolve("fixtures/native-v49/optimizer/benchmark-small-db");
  }

  private String[] args(String... extra) {
    String[] base = {
      "--settings", root().resolve("benchmark/perf/ladybug4j.jfc").toString(),
      "--perf-dir", perfDir.toString()
    };
    String[] all = new String[base.length + extra.length];
    System.arraycopy(base, 0, all, 0, base.length);
    System.arraycopy(extra, 0, all, base.length, extra.length);
    return all;
  }

  private List<Path> runDirectories() throws IOException {
    try (Stream<Path> entries = Files.list(perfDir)) {
      return entries.toList();
    }
  }

  @Test
  void summaryAgreesWithTheExecutionProfile() throws Exception {
    QueryProfiler.Arguments arguments =
        QueryProfiler.parse(
            args("--db", database().toString(), "--query", SCAN_EXTEND, "--warmups", "1"));
    assertEquals(CodegenOptions.Mode.INTERPRETED, arguments.codegen(), "the default mode");
    Path directory = QueryProfiler.run(arguments);
    assertTrue(Files.size(directory.resolve("query.jfr")) > 0);
    assertTrue(Files.readString(directory.resolve("summary.txt")).contains("prepare phases"));
    String json = Files.readString(directory.resolve("summary.json"));
    assertTrue(json.contains("\"codegenMode\": \"interpreted\""), json);
    assertTrue(json.contains("\"warmups\": 1"), json);

    Map<String, Long> expectedRows = new TreeMap<>();
    long rows;
    try (Database database = Database.open(database());
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(SCAN_EXTEND);
      try (QueryResult result = connection.execute(statement)) {
        rows = 0;
        for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
          rows += batch.rowCount();
          batch.close();
        }
        QueryProfile profile = result.profile();
        for (Pipeline pipeline : statement.plan().pipelines()) {
          for (PhysicalOperator operator : pipeline.operators()) {
            expectedRows.merge(
                operator.type().name(),
                profile.get(QueryProfile.Metric.OUTPUT_ROWS, operator.id()),
                Long::sum);
          }
        }
      }
    }

    ProfileSummary summary = summaryOf(directory);
    assertEquals(rows, summary.rows());
    Map<String, Long> summaryRows = new TreeMap<>();
    for (ProfileSummary.OperatorTime operator : summary.operators()) {
      summaryRows.put(operator.operatorType(), operator.outputRows());
      assertTrue(operator.morsels() > 0);
      assertTrue(operator.timeNanos() >= 0);
    }
    assertEquals(expectedRows, summaryRows);
    assertEquals(
        List.of("PARSE", "BIND", "STATISTICS", "PLAN", "OPTIMIZE", "MAP", "CODEGEN"),
        summary.phases().stream().map(ProfileSummary.Phase::name).toList());
    for (ProfileSummary.Phase phase : summary.phases()) {
      assertTrue(phase.nanos() >= 0, phase.toString());
    }
    assertFalse(summary.pipelines().isEmpty());
    for (ProfileSummary.PipelineTime pipeline : summary.pipelines()) {
      assertTrue(pipeline.workers() > 0);
      assertTrue(pipeline.wallNanos() >= 0 && pipeline.cpuNanos() >= 0);
    }
    Matcher allocated = Pattern.compile("\"allocatedBytes\": (\\d+)").matcher(json);
    assertTrue(allocated.find(), json);
    assertTrue(Long.parseLong(allocated.group(1)) > 0, "allocation is reported");
    assertTrue(summary.gcCount() >= 0 && summary.gcPauseNanos() >= 0);
    if (summary.gcCount() == 0) {
      assertEquals(0, summary.gcPauseNanos(), "no collection, no pause");
    }
    assertTrue(json.contains("\"gcCount\": " + summary.gcCount()), json);
    assertTrue(json.contains("\"gcPauseNanos\": " + summary.gcPauseNanos()), json);
    assertTrue(summary.topAllocatedTypes().size() <= ProfileSummary.TOP_ALLOCATED_TYPES);
    assertTrue(json.contains(System.getProperty("java.version")), json);
  }

  /** Re-aggregates the written recording; the inputs are placeholders. */
  private static ProfileSummary summaryOf(Path directory) throws Exception {
    List<RecordedEvent> events =
        new ArrayList<>(RecordingFile.readAllEvents(directory.resolve("query.jfr")));
    events.sort(Comparator.comparing(RecordedEvent::getStartTime));
    return ProfileSummary.from(
        new ProfileSummary.Inputs("db", "query", "eager", 1, "jdk", 1), events);
  }

  @Test
  void queryFromFile() throws Exception {
    Path file = perfDir.resolve("query.cypher");
    Files.writeString(file, SCAN_EXTEND + "\n");
    QueryProfiler.Arguments arguments =
        QueryProfiler.parse(
            args(
                "--db",
                database().toString(),
                "--query",
                "@" + file,
                "--codegen",
                "eager",
                "--warmups",
                "0"));
    assertEquals(SCAN_EXTEND, arguments.query());
    assertEquals(CodegenOptions.Mode.EAGER, arguments.codegen());
    Path directory = QueryProfiler.run(arguments);
    assertTrue(
        Files.readString(directory.resolve("summary.json")).contains("\"codegenMode\": \"eager\""));
  }

  @Test
  void adaptiveCodegenModeIsAccepted() throws IOException {
    Path file = perfDir.resolve("query.cypher");
    Files.writeString(file, SCAN_EXTEND);
    QueryProfiler.Arguments arguments =
        QueryProfiler.parse(
            args("--db", database().toString(), "--query", "@" + file, "--codegen", "adaptive"));
    assertEquals(CodegenOptions.Mode.ADAPTIVE, arguments.codegen());
  }

  @Test
  void missingDatabaseOrQueryFailsBeforeOpening() throws IOException {
    IllegalArgumentException noDatabase =
        assertThrows(
            IllegalArgumentException.class,
            () -> QueryProfiler.parse(args("--query", SCAN_EXTEND)));
    assertTrue(noDatabase.getMessage().contains("db"), noDatabase.getMessage());
    IllegalArgumentException noQuery =
        assertThrows(
            IllegalArgumentException.class,
            () -> QueryProfiler.parse(args("--db", database().toString())));
    assertTrue(noQuery.getMessage().contains("query"), noQuery.getMessage());
    IllegalArgumentException badWarmups =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                QueryProfiler.parse(args("--db", "x", "--query", SCAN_EXTEND, "--warmups", "-1")));
    assertTrue(badWarmups.getMessage().contains("warmups"), badWarmups.getMessage());
    assertEquals(List.of(), runDirectories());
  }

  @Test
  void unsupportedQueryFailsWithItsDiagnosticAndWritesNoSummary() throws IOException {
    String triangle =
        "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), (a)-[:knows]->(c) "
            + "RETURN a.ID, b.ID, c.ID";
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () ->
                QueryProfiler.run(
                    QueryProfiler.parse(
                        args(
                            "--db",
                            database().toString(),
                            "--query",
                            triangle,
                            "--warmups",
                            "0"))));
    assertEquals("LBJ-processor-intersect", failure.diagnosticId());
    assertEquals(List.of(), runDirectories());
  }
}
