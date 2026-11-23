package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;

/**
 * The child JVM of {@link HotLoopJitTest} (change 135.6): runs each input profile of {@link
 * #PROFILES} over the benchmark-small database {@code args[0]} for {@code args[1]} rounds, then
 * each of {@link #LARGE_PROFILES} over the mid-scale database {@code args[2]} for {@code args[3]}
 * rounds, one worker, under a flight recording of compilations, and prints one {@code COMPILED
 * <method> <level> <osr> <codeBytes>} line per compilation of a {@link #WATCHED} method, then
 * {@code DONE}.
 */
final class HotLoopJitGuard {

  /**
   * The input profiles: string and integer aggregate keys over one and two hops, and dense
   * dictionary string columns in a sort.
   */
  static final List<String> PROFILES =
      List.of(
          "MATCH (a:Person)-[:knows]->(b:Person) RETURN b.firstName, count(*)",
          "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, count(*), min(b.lastName)",
          "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) RETURN c.ID, count(*)",
          "MATCH (p:Person) RETURN p.firstName, p.lastName ORDER BY p.lastName, p.firstName");

  /**
   * Profiles over 300 000 persons, whose hash-table segments and dictionary windows run long enough
   * for on-stack replacement of a method that keeps its per-entry loop.
   */
  static final List<String> LARGE_PROFILES =
      List.of(
          "MATCH (a:Person)-[:KNOWS]->(b:Person) RETURN b.firstName, count(*)",
          "MATCH (p:Person) RETURN p.id, count(*)",
          "MATCH (p:Person) RETURN min(p.lastName)",
          "MATCH (p:Person) RETURN p.id ORDER BY p.id DESC LIMIT 10",
          "MATCH (p:Person) RETURN p.firstName, min(p.id), max(p.id)",
          "MATCH (p:Person) RETURN p.firstName, sum(p.id), avg(p.id)");

  /**
   * The methods change 135.6 restructured, and their new loop methods; the loops change 135.13
   * added for the grouped {@code MIN}/{@code MAX} and the top-k boundary pre-filter; the grouped
   * {@code COUNT}, {@code SUM} and {@code AVG} loops per state area of change 135.18.
   */
  static final Set<String> WATCHED =
      Set.of(
          "io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction::offerInt64sInArea",
          "io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries::groupByArea",
          "io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction::countStarsInArea",
          "io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction::sumInt64sInArea",
          "io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues::keepLongKeysAtMost",
          "io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor::fillPositions",
          "io.github.semyonsinchenko.ladybug4j.processor.HashTable$WorkerPartitions::appendEntries",
          "io.github.semyonsinchenko.ladybug4j.processor.HashTable$WorkerPartitions::writeHashes",
          "io.github.semyonsinchenko.ladybug4j.processor.HashTable$WorkerPartitions::writeListHeads",
          "io.github.semyonsinchenko.ladybug4j.processor.HashTable$WorkerPartitions::trackIds",
          "io.github.semyonsinchenko.ladybug4j.storage.Column::resolveDenseRanges",
          "io.github.semyonsinchenko.ladybug4j.storage.Column::writeDenseRanges");

  private HotLoopJitGuard() {}

  public static void main(String[] args) throws Exception {
    Path dump = Files.createTempFile("hot-loop-jit-guard", ".jfr");
    try (Recording recording = new Recording()) {
      recording.enable("jdk.Compilation").withThreshold(Duration.ZERO);
      recording.start();
      long rows = run(Path.of(args[0]), PROFILES, Integer.parseInt(args[1]));
      rows += run(Path.of(args[2]), LARGE_PROFILES, Integer.parseInt(args[3]));
      recording.stop();
      recording.dump(dump);
      System.out.println("ROWS " + rows);
    }
    try {
      for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
        RecordedMethod method = event.getValue("method");
        if (method == null) {
          continue;
        }
        String name = method.getType().getName() + "::" + method.getName();
        if (WATCHED.contains(name)) {
          System.out.println(
              "COMPILED "
                  + name
                  + " "
                  + event.getValue("compileLevel")
                  + " "
                  + event.getBoolean("isOsr")
                  + " "
                  + event.getLong("codeSize"));
        }
      }
    } finally {
      Files.deleteIfExists(dump);
    }
    System.out.println("DONE");
  }

  /** Runs every profile {@code rounds} times over {@code database} and returns the rows read. */
  private static long run(Path database, List<String> profiles, int rounds) {
    DatabaseOptions options = TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20));
    long rows = 0;
    try (Database db = Database.open(database, options);
        Connection connection = db.connect()) {
      List<PreparedStatement> statements = profiles.stream().map(connection::prepare).toList();
      for (int round = 0; round < rounds; round++) {
        for (PreparedStatement statement : statements) {
          try (QueryResult result = connection.execute(statement)) {
            for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
              rows += batch.rowCount();
              batch.close();
            }
          }
        }
      }
    }
    return rows;
  }
}
