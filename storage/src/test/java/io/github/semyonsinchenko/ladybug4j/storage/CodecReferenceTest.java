package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The retained reference decoder reproduces the native oracle captures for every fixed-width and
 * boolean column of the stage-07 fixture tables, so it is a valid oracle for the production codecs.
 */
class CodecReferenceTest {

  @Test
  void referenceDecoderReproducesThePersonCapture() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person")) {
      NodeTable table = opened.table();
      NodeScanFixtures.Capture capture =
          NodeScanFixtures.capture("scan-db/full-projection-person.txt");
      // Capture columns: _ID, id, i, w, b, k, s, d; stored columns 0..6 are id, i, w, b, k, s, d.
      int[] storedColumns = {0, 1, 2, 3, 4, 6};
      int[] captureColumns = {1, 2, 3, 4, 5, 7};
      int[] widths = {8, 8, 8, 1, 8, 4};
      for (int c = 0; c < storedColumns.length; c++) {
        long[] values = concat(opened.file(), table, storedColumns[c], widths[c], true, false);
        long[] nulls = concat(opened.file(), table, storedColumns[c], widths[c], true, true);
        assertEquals(capture.rows().size(), values.length);
        for (int row = 0; row < values.length; row++) {
          String expected = capture.rows().get(row)[captureColumns[c]];
          String where = "column " + storedColumns[c] + " row " + row;
          if (expected == null) {
            assertEquals(1, nulls[row], where);
            continue;
          }
          assertEquals(0, nulls[row], where);
          long value = values[row];
          switch (captureColumns[c]) {
            case 4 -> assertEquals(expected.equals("True") ? 1 : 0, value, where);
            case 7 -> assertEquals(LocalDate.parse(expected).toEpochDay(), (int) value, where);
            default -> assertEquals(Long.parseLong(expected), value, where);
          }
        }
      }
    }
  }

  @Test
  void referenceDecoderReproducesTheMultiGroupCapture() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-multi-group-db", "big")) {
      NodeTable table = opened.table();
      NodeScanFixtures.Capture capture =
          NodeScanFixtures.capture("scan-multi-group-db/full-projection-big.txt");
      long[] ids = concat(opened.file(), table, 0, 8, true, false);
      long[] values = concat(opened.file(), table, 1, 8, true, false);
      assertEquals(table.cardinality(), ids.length);
      assertEquals(capture.rows().size(), ids.length);
      for (String[] row : capture.rows()) {
        int offset = Integer.parseInt(row[0].substring(row[0].indexOf(':') + 1));
        assertEquals(Long.parseLong(row[1]), ids[offset], "id at offset " + offset);
        assertEquals(Long.parseLong(row[2]), values[offset], "v at offset " + offset);
      }
    }
  }

  private static long[] concat(
      PageFile file, NodeTable table, int columnId, int width, boolean signed, boolean nulls) {
    List<StorageMetadata.ColumnChunk> chunks = ReferenceDecoder.chunks(table, columnId);
    long[][] parts = new long[chunks.size()][];
    int total = 0;
    for (int i = 0; i < parts.length; i++) {
      parts[i] =
          nulls
              ? ReferenceDecoder.nulls(file, chunks.get(i))
              : ReferenceDecoder.values(file, chunks.get(i), width, signed);
      total += parts[i].length;
    }
    long[] out = new long[total];
    int at = 0;
    for (long[] part : parts) {
      System.arraycopy(part, 0, out, at, part.length);
      at += part.length;
    }
    return out;
  }
}
