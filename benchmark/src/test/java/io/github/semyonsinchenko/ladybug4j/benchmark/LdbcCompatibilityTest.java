package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The compatibility check over the committed {@code benchmark-small-db} fixture with a synthetic
 * manifest: argument validation, a passing and a differing entry, an excluded entry that still
 * fails and one that became runnable, and a known failure that still fails and one that passes now.
 * The expected rows of {@link #GENDER_COUNTS} are the native {@code agg-grouped-count-star} result
 * of the pipeline fixture manifest on the same database.
 */
@Timeout(120)
class LdbcCompatibilityTest {

  private static final String GENDER_COUNTS = "MATCH (p:Person) RETURN p.gender, COUNT(*);";
  private static final String NATIVE_GENDER_ROWS = "[[\"female\", \"136\"], [\"male\", \"114\"]]";
  private static final String TRIANGLE =
      "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), (a)-[:knows]->(c) "
          + "RETURN a.ID, b.ID, c.ID;";

  @TempDir Path scratch;

  private static Path database() {
    return Path.of(System.getProperty("ladybug4j.rootDir"))
        .resolve("fixtures/native-v49/optimizer/benchmark-small-db");
  }

  private static String entry(String name, String query, String extra) {
    return "{\"name\": \""
        + name
        + "\", \"kind\": \"query\", \"query\": \""
        + query.replace("\"", "\\\"")
        + "\""
        + extra
        + "}";
  }

  private Path manifest(String... entries) throws IOException {
    Path path = scratch.resolve("datasets-manifest.json");
    Files.writeString(
        path,
        "{\"ldbc\": [{\"scale\": \"0.1\", \"results\": {\"entries\": ["
            + String.join(", ", entries)
            + "]}}, {\"scale\": \"1\"}]}");
    return path;
  }

  private record Run(LdbcCompatibility.Summary summary, List<String> lines) {}

  private Run run(Path manifest, String threads) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    LdbcCompatibility.Summary summary;
    try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      summary =
          LdbcCompatibility.run(
              LdbcCompatibility.parse(
                  new String[] {
                    "--db", database().toString(),
                    "--manifest", manifest.toString(),
                    "--threads", threads
                  }),
              out);
    }
    return new Run(summary, bytes.toString(StandardCharsets.UTF_8).lines().toList());
  }

  @Test
  void argumentsAreValidatedBeforeAnythingOpens() {
    IllegalArgumentException missing =
        assertThrows(
            IllegalArgumentException.class,
            () -> LdbcCompatibility.parse(new String[] {"--manifest", "m.json"}));
    assertEquals("missing required argument db", missing.getMessage());
    for (String threads : List.of("0", "1,x", "", "-4")) {
      IllegalArgumentException invalid =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  LdbcCompatibility.parse(
                      new String[] {"--db", "x", "--manifest", "m.json", "--threads", threads}));
      assertTrue(invalid.getMessage().startsWith("threads must be"), invalid.getMessage());
    }
    assertEquals(
        LdbcCompatibility.DEFAULT_THREADS,
        LdbcCompatibility.parse(new String[] {"--db", "x", "--manifest", "m.json"}).threads());
    assertEquals(
        List.of(2, 3),
        LdbcCompatibility.parse(
                new String[] {"--db", "x", "--manifest", "m.json", "--threads", "2,3"})
            .threads());
  }

  @Test
  void aMissingDatabaseFailsBeforeOpening() throws IOException {
    Path manifest = manifest(entry("gender", GENDER_COUNTS, ", \"rows\": []"));
    IllegalArgumentException missing =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                LdbcCompatibility.run(
                    LdbcCompatibility.parse(
                        new String[] {
                          "--db", scratch.resolve("absent").toString(),
                          "--manifest", manifest.toString()
                        }),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)));
    assertTrue(missing.getMessage().startsWith("no database file at "), missing.getMessage());
  }

  @Test
  void everyEntryReportsOneLinePerWorkerCountAndAFailureDoesNotStopTheRun() throws IOException {
    Run run =
        run(
            manifest(
                entry("wrong", GENDER_COUNTS, ", \"rows\": [[\"female\", \"1\"]]"),
                entry("gender", GENDER_COUNTS, ", \"rows\": " + NATIVE_GENDER_ROWS),
                entry(
                    "triangle",
                    TRIANGLE,
                    ", \"excluded\": {\"diagnosticId\": \"LBJ-processor-intersect\"}")),
            "1,4");
    assertEquals(new LdbcCompatibility.Summary(2, 2, 2, 0), run.summary());
    assertEquals(
        List.of(
            "FAIL     wrong with 1 worker: native returned 1 rows, ladybug4j 2",
            "PASS     gender with 1 worker (2 rows)",
            "EXCLUDED triangle with 1 worker: fails at prepare with LBJ-processor-intersect",
            "FAIL     wrong with 4 workers: native returned 1 rows, ladybug4j 2",
            "PASS     gender with 4 workers (2 rows)",
            "EXCLUDED triangle with 4 workers: fails at prepare with LBJ-processor-intersect",
            "2 passed, 2 failed, 2 excluded, 0 known failures"),
        run.lines());
  }

  @Test
  void anExcludedQueryThatBecameRunnableFails() throws IOException {
    Run run =
        run(
            manifest(
                entry(
                    "runnable",
                    GENDER_COUNTS,
                    ", \"excluded\": {\"diagnosticId\": \"LBJ-processor-intersect\"}")),
            "1");
    assertEquals(1, run.summary().failures());
    assertEquals(
        "FAIL     runnable with 1 worker: no longer fails with LBJ-processor-intersect; capture"
            + " and record its native result (make ldbc-capture) and remove its exclusion",
        run.lines().getFirst());
  }

  @Test
  void aKnownFailureThatPassesNowFailsAndOneThatStillFailsIsReported() throws IOException {
    String known = ", \"knownFailure\": {\"change\": \"47.1\", \"reason\": \"synthetic\"}";
    Run run =
        run(
            manifest(
                entry("fixed", GENDER_COUNTS, ", \"rows\": " + NATIVE_GENDER_ROWS + known),
                entry("broken", GENDER_COUNTS, ", \"rows\": []" + known)),
            "1");
    assertEquals(new LdbcCompatibility.Summary(0, 1, 0, 1), run.summary());
    assertEquals(
        List.of(
            "FAIL     fixed with 1 worker: matches its native result now; remove its"
                + " known-failure entry (change 47.1)",
            "KNOWN    broken with 1 worker: change 47.1 (synthetic): native returned 0 rows,"
                + " ladybug4j 2",
            "0 passed, 1 failed, 0 excluded, 1 known failures"),
        run.lines());
  }

  @Test
  void theCommittedManifestParses() throws IOException {
    List<LdbcCompatibility.Entry> entries =
        LdbcCompatibility.entries(
            Files.readString(
                Path.of(System.getProperty("ladybug4j.rootDir"))
                    .resolve("benchmark/harness/datasets/datasets-manifest.json")));
    assertEquals("count-Comment", entries.getFirst().name());
    LdbcCompatibility.Entry q11 =
        entries.stream().filter(entry -> entry.name().equals("q11")).findFirst().orElseThrow();
    assertEquals("q11-full", q11.expected().full());
    assertEquals(List.of(new ResultComparator.OrderKey(0, true)), q11.expected().ordered());
  }
}
