package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The code generation report (design D11): goldens for a benchmark query with string and date
 * filters, a query whose nodes all share one run, and a fallback region, compared outside timing
 * lines with the generated class digest fixed. Run with {@code -Dladybug4j.updateGoldens=true} to
 * rewrite them.
 */
class CodegenExplainTest {

  static final Path GOLDENS = Path.of("src/test/resources/golden/codegen");

  /**
   * The filters are ordered by estimated selectivity, which the birthday and ID ranges decide: the
   * date filter (about 0.06) runs first, the string filter (0.1) second, and the ID filter (1)
   * last.
   */
  static final String MIXED =
      "MATCH (p:Person) WHERE p.ID > 10 AND p.firstName < \"M\""
          + " AND p.birthday > DATE(\"2001-01-01\") RETURN p.ID";

  /** A projection of a constant has no generated form: the region reports {@code INELIGIBLE}. */
  static final String FALLBACK = "MATCH (p:Person) WHERE p.ID > 10 RETURN p.ID, true";

  /** The report without its timing lines, with the generated class digest fixed. */
  static String stable(String report) {
    return report
        .lines()
        .filter(line -> !line.trim().startsWith("time "))
        // The adaptive batch count is run-dependent, like a timing field.
        .filter(line -> !line.trim().startsWith("adaptive batches="))
        .map(line -> line.replaceAll("Stage_[0-9a-f]{16}", "Stage_HASH"))
        .collect(Collectors.joining("\n", "", "\n"));
  }

  private static String report(Connection connection, String query) {
    return connection.prepare(query).explainCodegen();
  }

  @Test
  void goldenReports() throws IOException {
    try (Database database =
            CodegenModesTest.open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
        Connection connection = database.connect()) {
      String dates = report(connection, CodegenModesTest.DATES);
      assertTrue(dates.contains("run 0 rows"), dates);
      assertTrue(!dates.contains("scalar island") && !dates.contains("vector block"), dates);
      assertTrue(dates.contains("    barriers "), dates);
      assertTrue(dates.contains("status GENERATED"), dates);
      assertTrue(dates.matches("(?s).* class [1-9]\\d* bytes.*"), dates);
      golden("string-and-date-filters.txt", stable(dates));
      String mixed = report(connection, MIXED);
      assertTrue(mixed.contains("run 0 rows"), "one run for one domain:\n" + mixed);
      assertTrue(!mixed.contains("scalar island") && !mixed.contains("vector block"), mixed);
      golden("mixed-domain.txt", stable(mixed));
      String fallback = report(connection, FALLBACK);
      assertTrue(fallback.contains("status INELIGIBLE"), fallback);
      golden("fallback-region.txt", stable(fallback));
    }
  }

  @Test
  void twoWarmCacheReportsAreEqualOutsideTimingLines() {
    try (Database database =
            CodegenModesTest.open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
        Connection connection = database.connect()) {
      report(connection, CodegenModesTest.DATES);
      String first = report(connection, CodegenModesTest.DATES);
      String second = report(connection, CodegenModesTest.DATES);
      List<String> firstLines = first.lines().filter(l -> !l.trim().startsWith("time ")).toList();
      List<String> secondLines = second.lines().filter(l -> !l.trim().startsWith("time ")).toList();
      assertEquals(firstLines, secondLines);
      assertTrue(first.contains(" cache HIT "), first);
    }
  }

  private static void golden(String name, String rendering) throws IOException {
    Path golden = GOLDENS.resolve(name);
    if (Boolean.getBoolean("ladybug4j.updateGoldens")) {
      Files.createDirectories(GOLDENS);
      Files.writeString(golden, rendering);
    }
    assertTrue(Files.isRegularFile(golden), "missing golden " + golden);
    assertEquals(Files.readString(golden), rendering, name);
  }
}
