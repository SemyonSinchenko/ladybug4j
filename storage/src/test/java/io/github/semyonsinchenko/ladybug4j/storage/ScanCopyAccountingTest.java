package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Every byte copied from page memory into scan output is counted under its copy reason: dictionary
 * strings copy each emitted value's bytes exactly once, and the counters reconcile with the bytes
 * the test recomputes from the emitted batches: their layouts, rows, and string lengths, plus the
 * codec of the segment each emitted row came from.
 */
class ScanCopyAccountingTest {

  /** person columns: id, i, w (INT64), b (BOOL), k (INT64), s (STRING), d (DATE). */
  private static final int COLUMNS = 7;

  private static final int STRING_COLUMN = 5;

  /** The scan's counters and the DECODE bytes recomputed from its emitted batches. */
  private record Scanned(
      ScanMetrics.Snapshot metrics, long rows, long recomputedDecodeBytes, VectorLayout layout) {}

  private static Scanned scan(NodeScanFixtures.Opened opened, int columnId) {
    MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
    List<StorageMetadata.ColumnChunkData> segments =
        ReferenceDecoder.segments(opened.table(), columnId);
    try (MemoryScope scope = MemoryScope.create("copy-accounting", ScopeRole.QUERY);
        NodeTableScanState scan =
            opened
                .table()
                .scan(opened.file().acquireReadSnapshot(), List.of(columnId), governor, scope);
        DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      VectorLayout layout = scan.vectorLayouts().get(0);
      chunk.setVector(
          0, ValueVector.allocate(layout, chunk.capacity(), chunk.state(), governor, scope));
      long rows = 0;
      long recomputed = 0;
      while (scan.next(chunk)) {
        VectorView view = chunk.vector(0).view();
        for (int i = 0; i < view.count(); i++) {
          recomputed += copiedBytes(layout, view, i, segments, rows + i);
        }
        rows += chunk.rowCount();
      }
      return new Scanned(scan.metrics().snapshot(), rows, recomputed, layout);
    }
  }

  /**
   * The bytes emitted row {@code row} (scan position {@code position}; the fixture hides no row)
   * received by plain copy from page memory: a string's value bytes, or a fixed-width value stored
   * uncompressed at the output width. Bit-packed, constant, and boolean bodies are unpacked or
   * converted, never copied.
   */
  private static long copiedBytes(
      VectorLayout layout,
      VectorView view,
      int row,
      List<StorageMetadata.ColumnChunkData> segments,
      long position) {
    return switch (layout.form()) {
      case UTF8 -> view.isValid(row) ? view.utf8End(row) - view.utf8Start(row) : 0;
      case FIXED_WIDTH ->
          codecAt(segments, position) == CompressionType.UNCOMPRESSED.nativeCode()
              ? layout.byteWidth()
              : 0;
      default -> 0;
    };
  }

  private static int codecAt(List<StorageMetadata.ColumnChunkData> segments, long position) {
    long start = 0;
    for (StorageMetadata.ColumnChunkData segment : segments) {
      if (position < start + segment.numValues()) {
        return segment.metadata().compression().compressionCode();
      }
      start += segment.numValues();
    }
    throw new AssertionError("position " + position + " leaves the column");
  }

  @Test
  void dictionaryStringBytesAreCopiedExactlyOnce() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person")) {
      Scanned scanned = scan(opened, STRING_COLUMN);
      assertEquals(10000, scanned.rows());
      assertTrue(scanned.recomputedDecodeBytes() > 0);
      assertEquals(
          scanned.recomputedDecodeBytes(),
          scanned.metrics().bytesCopiedByReason()[CopyReason.DECODE.ordinal()]);
      assertTrue(
          scanned.metrics().bytesDecodedToScratch() > 0,
          "dictionary indexes and offsets decode into scratch, not into the output");
    }
  }

  @Test
  void copyCountersReconcileWithTheEmittedBatches() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person")) {
      NodeTable table = opened.table();
      long fixedWidthCopies = 0;
      boolean sawBoolean = false;
      boolean sawNullable = false;
      for (int columnId = 0; columnId < COLUMNS; columnId++) {
        Scanned scanned = scan(opened, columnId);
        assertEquals(table.cardinality(), scanned.rows());
        long[] copied = scanned.metrics().bytesCopiedByReason();
        assertEquals(
            scanned.recomputedDecodeBytes(),
            copied[CopyReason.DECODE.ordinal()],
            "column " + columnId);
        for (CopyReason reason : CopyReason.values()) {
          if (reason != CopyReason.DECODE) {
            assertEquals(0, copied[reason.ordinal()], "column " + columnId + " " + reason);
          }
        }
        if (scanned.layout().form() == VectorLayout.Form.FIXED_WIDTH) {
          fixedWidthCopies += scanned.recomputedDecodeBytes();
        }
        sawBoolean |= scanned.layout().form() == VectorLayout.Form.BOOLEAN;
        sawNullable |= scanned.layout().nullable() && scanned.metrics().bytesDecompressed() > 0;
      }
      assertTrue(fixedWidthCopies > 0, "the fixture stores some fixed-width segment uncompressed");
      assertTrue(sawBoolean && sawNullable, "boolean and null-bearing columns are covered");
    }
  }

  @Test
  void scatteredDictionaryReferencesDecodeOnlyTheirOwnOffsets(@TempDir Path dir) throws Exception {
    // One chunked group, one dictionary: the first morsel references 2,048 distinct strings, the
    // second only the first and the last, so its index span is far wider than its rows.
    int rows = 2 * Limits.DEFAULT_VECTOR_CAPACITY;
    long[] values = new long[rows];
    boolean[] nulls = new boolean[rows];
    String[] expected = new String[rows];
    for (int i = 0; i < rows; i++) {
      if (i < Limits.DEFAULT_VECTOR_CAPACITY) {
        expected[i] = "v" + i;
      } else if (i == Limits.DEFAULT_VECTOR_CAPACITY + 5) {
        expected[i] = "v0";
      } else if (i == rows - 1) {
        expected[i] = "v" + (Limits.DEFAULT_VECTOR_CAPACITY - 1);
      }
      nulls[i] = expected[i] == null;
      values[i] = nulls[i] ? 0 : SyntheticScanTable.encodeString(expected[i]);
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("strings")
            .rowsPerChunkedGroup(rows)
            .column(
                "s",
                SyntheticScanTable.STRING_TYPE,
                values,
                nulls,
                SyntheticScanTable.SegmentCodec.DICTIONARY)
            .build(dir);
    MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
    try (PageFile file = opened.file();
        MemoryScope scope = MemoryScope.create("sparse-strings", ScopeRole.QUERY);
        NodeTableScanState scan =
            opened.table().scan(file.acquireReadSnapshot(), List.of(0), governor, scope);
        DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      chunk.setVector(
          0,
          ValueVector.allocate(
              scan.vectorLayouts().get(0), chunk.capacity(), chunk.state(), governor, scope));
      int row = 0;
      long emittedBytes = 0;
      while (scan.next(chunk)) {
        VectorView view = chunk.vector(0).view();
        for (int i = 0; i < view.count(); i++, row++) {
          if (expected[row] == null) {
            assertTrue(!view.isValid(i), "row " + row);
            continue;
          }
          byte[] bytes = new byte[(int) (view.utf8End(i) - view.utf8Start(i))];
          java.lang.foreign.MemorySegment.copy(
              view.data(),
              java.lang.foreign.ValueLayout.JAVA_BYTE,
              view.utf8Start(i),
              bytes,
              0,
              bytes.length);
          assertEquals(expected[row], new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
          emittedBytes += bytes.length;
        }
      }
      assertEquals(rows, row);
      ScanMetrics.Snapshot metrics = scan.metrics().snapshot();
      assertEquals(emittedBytes, metrics.bytesCopiedByReason()[CopyReason.DECODE.ordinal()]);
      // Indexes of both morsels plus one dense offset window; the sparse morsel adds only its two
      // rows' pairs, not a second window of about 2,049 offsets.
      long denseBound = (long) rows * 8 + (Limits.DEFAULT_VECTOR_CAPACITY + 2) * 8L + 64;
      assertTrue(
          metrics.bytesDecodedToScratch() <= denseBound,
          "scratch decode " + metrics.bytesDecodedToScratch() + " exceeds " + denseBound);
    }
  }
}
