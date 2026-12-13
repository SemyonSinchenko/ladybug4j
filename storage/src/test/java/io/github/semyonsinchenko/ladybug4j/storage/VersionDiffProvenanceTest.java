package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The {@code format/ladybug-profiles} "Audited paths are complete" scenario: {@code
 * provenance/version-47-to-49-diff.md} names every decoded serialization path either as changed,
 * with a committed exercising fixture, or as audited and unchanged.
 */
class VersionDiffProvenanceTest {

  private static final String HEADER =
      "| Path | Status | v0.22.1 source | Storage-version gate | Layout | Exercising fixture |";

  private static final List<String> DECODED_PATHS =
      List.of(
          "database header",
          "catalog entries",
          "logical type frames",
          "table statistics",
          "column chunk and segment metadata",
          "codecs",
          "version info",
          "CSR headers",
          "hash index",
          "ART index",
          "WAL records");

  private static final Pattern FIXTURE = Pattern.compile("`([^`]+)`");

  @Test
  void everyDecodedPathIsRecordedAsChangedWithAFixtureOrAuditedUnchanged() throws IOException {
    Map<String, String[]> rows = rows();
    for (String path : DECODED_PATHS) {
      String[] row = rows.get(path);
      assertTrue(row != null, "no provenance row for " + path);
      String status = row[1];
      assertTrue(
          status.startsWith("changed") || status.equals("audited-unchanged"),
          path + ": status " + status);
      assertFalse(row[2].isBlank(), path + ": no v0.22.1 source");
      if (status.startsWith("changed")) {
        boolean exercised = false;
        Matcher fixture = FIXTURE.matcher(row[5]);
        while (fixture.find()) {
          exercised |= Files.exists(Fixtures.ROOT.resolve(fixture.group(1)));
        }
        assertTrue(exercised, path + ": no committed exercising fixture in " + row[5]);
      }
    }
  }

  private static Map<String, String[]> rows() throws IOException {
    List<String> lines =
        Files.readAllLines(Fixtures.ROOT.resolve("provenance/version-47-to-49-diff.md"));
    int header = lines.indexOf(HEADER);
    assertTrue(header >= 0, "the diff table header is missing");
    Map<String, String[]> rows = new LinkedHashMap<>();
    for (int i = header + 2; i < lines.size() && lines.get(i).startsWith("|"); i++) {
      String line = lines.get(i);
      String[] cells = line.substring(1, line.length() - 1).split("\\|", -1);
      assertEquals(6, cells.length, line);
      for (int c = 0; c < cells.length; c++) {
        cells[c] = cells[c].strip();
      }
      rows.put(cells[0], cells);
    }
    return rows;
  }
}
