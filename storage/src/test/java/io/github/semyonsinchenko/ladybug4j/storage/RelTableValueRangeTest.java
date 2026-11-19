package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/**
 * {@link RelTable#valueRange} (change 135.8, design D1): the union of the column chunks' statistics
 * over both stored directions. The fixture's {@code knows} rows carry {@code w = 1000 + index} for
 * 6159 rows and {@code ts} from {@code 2020-01-01 00:00:00} to {@code 2020-01-28 00:00:59}
 * (tools/generate-csr-scan-fixtures.py, {@code build_knows_edges}).
 */
class RelTableValueRangeTest {

  private static double micros(String text) {
    LocalDateTime time = LocalDateTime.parse(text);
    return time.toEpochSecond(ZoneOffset.UTC) * 1_000_000.0;
  }

  @Test
  void integerAndTimestampColumnsHaveTheirChunkRanges() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      assertEquals("w", table.columnName(2));
      assertArrayEquals(new double[] {1000, 7158}, table.valueRange(2));
      assertEquals("ts", table.columnName(4));
      assertArrayEquals(
          new double[] {micros("2020-01-01T00:00:00"), micros("2020-01-28T00:00:59")},
          table.valueRange(4));
    }
  }

  @Test
  void stringsAndIdsHaveNoRange() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      assertEquals("note", table.columnName(3));
      assertNull(table.valueRange(3));
      assertNull(table.valueRange(0), "the neighbor ID column");
      assertNull(table.valueRange(1), "the _ID column");
    }
  }
}
