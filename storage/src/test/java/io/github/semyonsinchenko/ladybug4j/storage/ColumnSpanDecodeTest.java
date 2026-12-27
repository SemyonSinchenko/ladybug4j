package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Ascending node (int) and CSR (long) positions with small gaps decode as one block-aligned span
 * through decode scratch and a gather. Every fixed-width column of the native node-scan fixtures
 * (every integer width, ALP doubles and floats with exceptions, 128-bit integers and decimals,
 * every timestamp unit, constant and uncompressed bodies, nulls, several segments) decodes the same
 * values and validity through spans as one position at a time, at densities on both sides of the
 * span gap and of the sparse spacing that narrows it.
 */
class ColumnSpanDecodeTest {

  private static final String[][] TABLES = {
    {"scan-db", "person"},
    {"scan-multi-group-db", "big"},
    {"int-widths-db", "I"},
    {"floats-db", "F"},
    {"exact-db", "N"},
    {"temporal-db", "N"},
  };

  private static final int BATCH = Limits.DEFAULT_VECTOR_CAPACITY;

  @Test
  void spansDecodeLikeOnePositionAtATime() {
    int columns = 0;
    long spanRows = 0;
    for (String[] spec : TABLES) {
      try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(spec[0], spec[1]);
          MemoryScope scope = MemoryScope.create("column-span", ScopeRole.WORKER)) {
        MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
        NodeTable table = opened.table();
        StorageMetadata.ChunkedGroupBody body =
            opened.storage().nodeGroups().get(0).checkpointed().body();
        for (int columnId = 0; columnId < table.columnCount(); columnId++) {
          StorageMetadata.ColumnChunk chunk = body.chunks().get(columnId);
          long rows = 0;
          for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
            rows += segment.numValues();
          }
          ScanMetrics metrics = new ScanMetrics();
          try (PagePins pins = new PagePins(opened.cache(), 16, metrics);
              DecodeScratch scratch = new DecodeScratch(governor, scope);
              DataChunk out = DataChunk.create(BATCH, governor, scope);
              DataChunk one = DataChunk.create(BATCH, governor, scope)) {
            Column column =
                Column.open(
                    table.tableName(),
                    columnId,
                    table.columnName(columnId),
                    table.columnType(columnId),
                    chunk,
                    pins,
                    scratch,
                    rows,
                    metrics);
            Column.ValueForm form = column.form();
            if (form != Column.ValueForm.INTEGER
                && form != Column.ValueForm.FLOATING
                && form != Column.ValueForm.WIDE) {
              continue;
            }
            out.setVector(
                0, ValueVector.allocate(column.layout(), BATCH, out.state(), governor, scope));
            one.setVector(
                0, ValueVector.allocate(column.layout(), BATCH, one.state(), governor, scope));
            String where = spec[0] + "." + spec[1] + " column " + table.columnName(columnId);
            Random random = new Random(1352_1L + columnId);
            for (double keep : new double[] {1.0, 0.9, 0.5, 0.2, 0.06, 0.03, 0.02, 0.01}) {
              spanRows +=
                  compare(
                      column,
                      pins,
                      out,
                      one,
                      positions(random, rows, keep),
                      where + " keep " + keep);
            }
            for (int stride : new int[] {2, 16, 17, 31, 64, 65}) {
              long[] strided = new long[(int) ((rows + stride - 1) / stride)];
              for (int i = 0; i < strided.length; i++) {
                strided[i] = (long) i * stride;
              }
              compare(column, pins, out, one, strided, where + " stride " + stride);
            }
            assertEquals(0, pins.outstandingPins(), where);
            columns++;
          }
        }
      }
    }
    assertTrue(columns > 60, "fixture corpus covered " + columns + " fixed-width columns");
    assertTrue(spanRows > 0);
  }

  @Test
  void sparseBatchesBridgeOnlySmallGaps() {
    assertEquals(64, Column.spanGap(2048, 0, 2048L * 31));
    assertEquals(8, Column.spanGap(2048, 0, 2048L * 32 - 1));
    assertEquals(8, Column.spanGap(1, 5, 5 + 31));
    assertEquals(64, Column.spanGap(1, 5, 5));
    assertEquals(64, Column.spanGap(3, 900, 100));
    assertEquals(8, Column.spanGap(2, 0, Long.MAX_VALUE - 1));
  }

  /** Ascending positions of {@code [0, rows)}, each kept with probability {@code keep}. */
  private static long[] positions(Random random, long rows, double keep) {
    long[] positions = new long[(int) rows];
    int count = 0;
    for (long position = 0; position < rows; position++) {
      if (random.nextDouble() < keep) {
        positions[count++] = position;
      }
    }
    return Arrays.copyOf(positions, count);
  }

  /**
   * Decodes {@code positions} in batches through {@link Column#scan(long[], int, ValueVector)} and
   * one position at a time, and compares values and validity; returns the rows compared.
   */
  private static long compare(
      Column column, PagePins pins, DataChunk out, DataChunk one, long[] positions, String where) {
    int width = column.layout().byteWidth();
    ValueVector batch = out.vector(0);
    ValueVector single = one.vector(0);
    for (int from = 0; from < positions.length; from += BATCH) {
      int count = Math.min(BATCH, positions.length - from);
      long[] rows = Arrays.copyOfRange(positions, from, from + count);
      int[] nodeRows = new int[count];
      for (int i = 0; i < count; i++) {
        nodeRows[i] = Math.toIntExact(rows[i]);
      }
      column.scan(rows, count, batch);
      pins.endWindow();
      compareRows(column, pins, batch, single, rows, count, width, where + " (CSR positions)");
      column.scan(nodeRows, count, batch);
      pins.endWindow();
      compareRows(column, pins, batch, single, rows, count, width, where + " (node positions)");
    }
    return positions.length;
  }

  /** Compares rows {@code [0, count)} of {@code batch} with a one-position decode of each row. */
  private static void compareRows(
      Column column,
      PagePins pins,
      ValueVector batch,
      ValueVector single,
      long[] rows,
      int count,
      int width,
      String where) {
    VectorView actual = batch.openWriteView(0, count);
    for (int i = 0; i < count; i++) {
      column.scan(new long[] {rows[i]}, 1, single);
      pins.endWindow();
      VectorView expected = single.openWriteView(0, 1);
      String at = where + " position " + rows[i];
      assertEquals(expected.isValid(0), actual.isValid(i), at);
      if (expected.isValid(0)) {
        MemorySegment want = expected.data().asSlice((long) expected.base() * width, width);
        MemorySegment got = actual.data().asSlice(((long) actual.base() + i) * width, width);
        assertEquals(-1L, want.mismatch(got), at);
      }
    }
  }
}
