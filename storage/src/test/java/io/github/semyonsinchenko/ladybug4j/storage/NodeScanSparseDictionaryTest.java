package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Scenarios of "Scattered dictionary offsets decode per page run": a semi mask scatters a morsel's
 * rows across a dictionary of distinct eight-byte strings (row {@code i} holds dictionary entry
 * {@code i}), so the referenced index span is sparse and the scan gathers only the referenced
 * offset pairs, one pin per offset page. Every scenario runs with bit-packed and uncompressed
 * offsets, authored like native: one start offset per string, the last string ending at the data
 * length.
 */
class NodeScanSparseDictionaryTest {

  @TempDir Path dir;

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("sparse-dictionary-test", ScopeRole.QUERY);
    governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    scope.close();
  }

  private static String entry(int index) {
    return String.format("s%07d", index);
  }

  private SyntheticScanTable table(int entries) {
    long[] values = new long[entries];
    for (int i = 0; i < entries; i++) {
      values[i] = SyntheticScanTable.encodeString(entry(i));
    }
    return SyntheticScanTable.named("sparse")
        .rowsPerChunkedGroup(entries)
        .column(
            "s",
            SyntheticScanTable.STRING_TYPE,
            values,
            null,
            SyntheticScanTable.SegmentCodec.DICTIONARY);
  }

  private static SemiMask mask(NodeTable table, List<Integer> rows) {
    SemiMask mask = TestSemiMasks.create(table.cardinality() - 1);
    for (int row : rows) {
      mask.mask(row);
    }
    mask.enable();
    return mask;
  }

  private NodeTableScanState scan(NodeTable table, SemiMask mask) {
    return table.scan(
        table.file().acquireReadSnapshot(),
        List.of(0),
        new HashMap<>(),
        mask,
        null,
        governor,
        scope);
  }

  private DataChunk chunkFor(NodeTableScanState scan) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    chunk.setVector(
        0,
        ValueVector.allocate(
            scan.vectorLayouts().get(0), chunk.capacity(), chunk.state(), governor, scope));
    return chunk;
  }

  /** Scans every masked row, checks each value, and returns the emitted value bytes. */
  private static long scanAll(NodeTableScanState scan, DataChunk chunk, List<Integer> rows) {
    int emitted = 0;
    long bytes = 0;
    while (scan.next(chunk)) {
      VectorView view = chunk.vector(0).view();
      for (int i = 0; i < view.count(); i++, emitted++) {
        assertTrue(view.isValid(i));
        byte[] value = new byte[(int) (view.utf8End(i) - view.utf8Start(i))];
        MemorySegment.copy(
            view.data(), ValueLayout.JAVA_BYTE, view.utf8Start(i), value, 0, value.length);
        assertEquals(
            entry(rows.get(emitted)),
            new String(value, StandardCharsets.UTF_8),
            "row " + rows.get(emitted));
        bytes += value.length;
      }
      assertEquals(0, scan.frames().outstandingPins());
    }
    assertEquals(rows.size(), emitted);
    return bytes;
  }

  @ParameterizedTest
  @EnumSource(
      value = SyntheticScanTable.SegmentCodec.class,
      names = {"BITPACKED", "UNCOMPRESSED"})
  void scatteredOffsetsInOnePageTakeOnePin(SyntheticScanTable.SegmentCodec offsetCodec) {
    // 480 eight-byte offsets fill less than one page in either codec, and 3,840 data bytes too.
    int entries = 480;
    List<Integer> rows = new ArrayList<>();
    for (int row = 0; row < 396; row += 4) {
      rows.add(row);
    }
    rows.add(entries - 1);
    SyntheticScanTable.Opened opened =
        table(entries).dictionaryOffsets(offsetCodec, false).build(dir);
    try (opened;
        NodeTableScanState scan = scan(opened.table(), mask(opened.table(), rows));
        DataChunk chunk = chunkFor(scan)) {
      long bytes = scanAll(scan, chunk, rows);
      ScanMetrics.Snapshot metrics = scan.metrics().snapshot();
      int valid = rows.size();
      // The index decode takes one pin per contiguous position run, and no two masked rows are
      // adjacent; the offsets and the data each take one pin for the whole morsel.
      assertEquals(valid + 1 + 1, metrics.pagePins());
      // One index per row, two offsets per row except the last entry's single start offset, and
      // one decoded value per copied data byte.
      assertEquals(valid + (2L * valid - 1) + bytes, metrics.valuesDecoded());
      assertEquals(8L * valid + 16L * valid, metrics.bytesDecodedToScratch());
      assertEquals(bytes, metrics.bytesCopiedByReason()[CopyReason.DECODE.ordinal()]);
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = SyntheticScanTable.SegmentCodec.class,
      names = {"BITPACKED", "UNCOMPRESSED"})
  void anOffsetPairCrossingAnOffsetPageDecodes(SyntheticScanTable.SegmentCodec offsetCodec) {
    int entries = 2 * Limits.DEFAULT_VECTOR_CAPACITY;
    // Offsets reach 8 * (entries - 1) = 32,760, which bit-packs into 15 bits.
    int offsetsPerPage =
        offsetCodec == SyntheticScanTable.SegmentCodec.UNCOMPRESSED
            ? NativeFormat.PAGE_SIZE / 8
            : NativeFormat.PAGE_SIZE * 8 / 15;
    // Entry offsetsPerPage - 1 starts at the last offset of the first offset page and ends at the
    // first offset of the second; the outer rows keep the morsel's span sparse.
    List<Integer> rows = List.of(0, offsetsPerPage - 1, entries - 1);
    SyntheticScanTable.Opened opened =
        table(entries).dictionaryOffsets(offsetCodec, false).build(dir);
    try (opened;
        NodeTableScanState scan = scan(opened.table(), mask(opened.table(), rows));
        DataChunk chunk = chunkFor(scan)) {
      scanAll(scan, chunk, rows);
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = SyntheticScanTable.SegmentCodec.class,
      names = {"BITPACKED", "UNCOMPRESSED"})
  void aCorruptScatteredOffsetPublishesNothing(SyntheticScanTable.SegmentCodec offsetCodec)
      throws Exception {
    int entries = 480;
    List<Integer> rows = new ArrayList<>();
    for (int row = 0; row < 396; row += 4) {
      rows.add(row);
    }
    rows.add(entries - 1);
    // Entry 200's pair is (offset 200, offset 201); offset 201 either drops below offset 200 or
    // leaves the 3,840-byte data buffer.
    for (long corrupt : new long[] {0, 1_000_000}) {
      Path build = Files.createDirectory(dir.resolve(offsetCodec + "-" + corrupt));
      SyntheticScanTable.Opened opened =
          table(entries)
              .dictionaryOffsets(offsetCodec, false)
              .corruptDictionaryOffset(201, corrupt)
              .build(build);
      try (opened;
          NodeTableScanState scan = scan(opened.table(), mask(opened.table(), rows));
          DataChunk chunk = chunkFor(scan)) {
        FormatException failure = assertThrows(FormatException.class, () -> scan.next(chunk));
        assertTrue(
            failure
                .getMessage()
                .contains(
                    "dictionary (synthetic dictionary sub-chunk): dictionary string 200 spans"
                        + " offsets [1600, "
                        + corrupt
                        + ")"),
            failure.getMessage());
        assertEquals(0, scan.frames().outstandingPins());
        assertEquals(0, opened.cache().status().outstandingPins());
        // Only the index page and the offset page were read: no data page, so no byte was copied.
        assertEquals(2, opened.cache().status().loads());
        assertFalse(chunk.rowCount() > 0, "no row is published");
      }
    }
  }
}
