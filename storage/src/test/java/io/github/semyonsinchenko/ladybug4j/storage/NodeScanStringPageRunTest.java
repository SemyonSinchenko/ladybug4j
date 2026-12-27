package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Scenarios of "Dictionary string copies pin per page run": one morsel of distinct short strings in
 * dictionary order, whose bytes span a few dictionary data pages, takes one data pin per touched
 * page, copies each value's bytes exactly, and keeps the per-scan counter totals. The offsets are
 * authored like native (one start offset per string), so the dense offset window is one decode call
 * over one offset page.
 */
class NodeScanStringPageRunTest {

  /** Rows of the single morsel; their indexes and offsets each fit in one page. */
  private static final int ROWS = 2000;

  @TempDir Path dir;

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("string-page-run-test", ScopeRole.QUERY);
    governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    scope.close();
  }

  /** Distinct strings of {@code width} bytes; the first appearance order is the row order. */
  private static String value(int row, int width) {
    return String.format("s%0" + (width - 1) + "d", row);
  }

  private static SyntheticScanTable.Opened build(Path where, int width) {
    long[] values = new long[ROWS];
    for (int i = 0; i < ROWS; i++) {
      values[i] = SyntheticScanTable.encodeString(value(i, width));
    }
    return SyntheticScanTable.named("strings")
        .rowsPerChunkedGroup(ROWS)
        .dictionaryOffsets(SyntheticScanTable.SegmentCodec.BITPACKED, false)
        .column(
            "s",
            SyntheticScanTable.STRING_TYPE,
            values,
            null,
            SyntheticScanTable.SegmentCodec.DICTIONARY)
        .build(where);
  }

  /** Scans the whole table, checks every value byte for byte, and returns the counters. */
  private ScanMetrics.Snapshot scanAll(SyntheticScanTable.Opened opened, int width) {
    try (NodeTableScanState scan =
            opened.table().scan(opened.file().acquireReadSnapshot(), List.of(0), governor, scope);
        DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      chunk.setVector(
          0,
          ValueVector.allocate(
              scan.vectorLayouts().get(0), chunk.capacity(), chunk.state(), governor, scope));
      int row = 0;
      while (scan.next(chunk)) {
        VectorView view = chunk.vector(0).view();
        for (int i = 0; i < view.count(); i++, row++) {
          byte[] bytes = new byte[(int) (view.utf8End(i) - view.utf8Start(i))];
          MemorySegment.copy(
              view.data(), ValueLayout.JAVA_BYTE, view.utf8Start(i), bytes, 0, bytes.length);
          assertArrayEquals(
              value(row, width).getBytes(StandardCharsets.UTF_8), bytes, "row " + row);
        }
        assertEquals(0, scan.frames().outstandingPins());
      }
      assertEquals(ROWS, row);
      assertEquals(0, opened.cache().status().outstandingPins());
      return scan.metrics().snapshot();
    }
  }

  /** The empty string and one string of each length from 1 to 8, all distinct. */
  private static final String[] SHORT = {
    "", "a", "bc", "def", "ghij", "klmno", "pqrstu", "vwxyz01", "23456789"
  };

  /**
   * Rows reference the short strings in a stride of five, so no two consecutive rows are adjacent
   * in the dictionary: every value is its own short run, copied by the overlapping word, int and
   * byte accesses, and every byte of every length arrives exactly.
   */
  @Test
  void shortValuesOfEveryLengthCopyExactly() {
    long[] values = new long[ROWS];
    for (int i = 0; i < ROWS; i++) {
      values[i] = SyntheticScanTable.encodeString(SHORT[i * 5 % SHORT.length]);
    }
    try (SyntheticScanTable.Opened opened =
            SyntheticScanTable.named("short")
                .rowsPerChunkedGroup(ROWS)
                .column(
                    "s",
                    SyntheticScanTable.STRING_TYPE,
                    values,
                    null,
                    SyntheticScanTable.SegmentCodec.DICTIONARY)
                .build(dir);
        NodeTableScanState scan =
            opened.table().scan(opened.file().acquireReadSnapshot(), List.of(0), governor, scope);
        DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      chunk.setVector(
          0,
          ValueVector.allocate(
              scan.vectorLayouts().get(0), chunk.capacity(), chunk.state(), governor, scope));
      int row = 0;
      while (scan.next(chunk)) {
        VectorView view = chunk.vector(0).view();
        for (int i = 0; i < view.count(); i++, row++) {
          byte[] bytes = new byte[(int) (view.utf8End(i) - view.utf8Start(i))];
          MemorySegment.copy(
              view.data(), ValueLayout.JAVA_BYTE, view.utf8Start(i), bytes, 0, bytes.length);
          assertArrayEquals(
              SHORT[row * 5 % SHORT.length].getBytes(StandardCharsets.UTF_8), bytes, "row " + row);
        }
      }
      assertEquals(ROWS, row);
    }
  }

  private static long dataPages(int width) {
    return ((long) ROWS * width + NativeFormat.PAGE_SIZE - 1) / NativeFormat.PAGE_SIZE;
  }

  @Test
  void oneDataPinPerTouchedPage() {
    // Eight-byte values tile the 4 KiB pages exactly: 16,000 bytes over four pages.
    try (SyntheticScanTable.Opened opened = build(dir, 8)) {
      ScanMetrics.Snapshot metrics = scanAll(opened, 8);
      assertEquals(4, dataPages(8));
      // One index pin and one offset-window pin, then one pin per data page.
      assertEquals(1 + 1 + dataPages(8), metrics.pagePins());
    }
  }

  @Test
  void aValueCrossingADataPageIsSplitAndExact() {
    // Seven-byte values: value 585 occupies bytes [4095, 4102) and crosses the first page end.
    try (SyntheticScanTable.Opened opened = build(dir, 7)) {
      ScanMetrics.Snapshot metrics = scanAll(opened, 7);
      assertTrue(NativeFormat.PAGE_SIZE % 7 != 0);
      assertEquals(4, dataPages(7));
      assertEquals(1 + 1 + dataPages(7), metrics.pagePins());
    }
  }

  @Test
  void batchedCountersKeepTheirTotalsAndRepeat() throws Exception {
    ScanMetrics.Snapshot first;
    ScanMetrics.Snapshot second;
    try (SyntheticScanTable.Opened opened = build(Files.createDirectory(dir.resolve("first")), 7)) {
      first = scanAll(opened, 7);
    }
    try (SyntheticScanTable.Opened opened =
        build(Files.createDirectory(dir.resolve("second")), 7)) {
      second = scanAll(opened, 7);
    }
    assertEquals(first, second);
    assertEquals(7L * ROWS, first.bytesCopiedByReason()[CopyReason.DECODE.ordinal()]);
  }

  /**
   * Every counter except pins and hits, computed from the authored geometry: indexes in one
   * bit-packed page, {@code ROWS} offsets in one bit-packed page, and the data pages.
   */
  @Test
  void everyCounterMatchesTheAuthoredTable() {
    int width = 7;
    try (SyntheticScanTable.Opened opened = build(dir, width)) {
      ScanMetrics.Snapshot metrics = scanAll(opened, width);
      long dataBytes = (long) ROWS * width;
      long pages = 1 + 1 + dataPages(width);
      assertEquals(pages, metrics.pagesRead());
      assertEquals(pages * NativeFormat.PAGE_SIZE, metrics.bytesRead());
      assertArrayEquals(
          new long[ScanMetrics.SkipReason.values().length], metrics.pagesSkippedByReason());
      assertEquals(0, metrics.chunkedGroupsSkipped());
      assertEquals(0, metrics.segmentsSkipped());
      // No null side-chunk and only scratch-bound integer decodes.
      assertEquals(0, metrics.bytesDecompressed());
      // ROWS eight-byte indexes and the offset window of ROWS starts; the last end is the data
      // length, not a decoded value.
      assertEquals(8L * ROWS + 8L * ROWS, metrics.bytesDecodedToScratch());
      long[] copied = new long[CopyReason.values().length];
      copied[CopyReason.DECODE.ordinal()] = dataBytes;
      assertArrayEquals(copied, metrics.bytesCopiedByReason());
      assertEquals(ROWS + ROWS + dataBytes, metrics.valuesDecoded());
      assertEquals(0, metrics.rowsDroppedByVisibility());
      assertEquals(0, metrics.rowsDroppedByPredicates());
      assertEquals(0, metrics.rowsDroppedByNeighborMask());
      assertEquals(0, metrics.rowsDroppedBySemiMask());
      assertEquals(0, metrics.parentsServed());
      assertEquals(0, metrics.childrenEmitted());
      assertEquals(1, metrics.morselsEmitted(), "one morsel");
    }
  }
}
