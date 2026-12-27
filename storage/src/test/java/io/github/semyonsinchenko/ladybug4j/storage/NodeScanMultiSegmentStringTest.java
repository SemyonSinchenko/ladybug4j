package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Scans of {@code node-scan/scan-multi-segment-string-db}, whose STRING column chunk native {@code
 * v0.22.1} stores as several segments with one dictionary each: full scans against the manifest's
 * native facts, morsels, selections, and semi masks across every segment boundary against the
 * captured boundary windows, copy accounting, and the open-time rejection of malformed segment
 * dictionaries.
 */
class NodeScanMultiSegmentStringTest {

  static final String DATABASE = "scan-multi-segment-string-db";
  static final String TABLE = "ms";
  private static final int STRING_COLUMN = 1;

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("multi-segment-string-test", ScopeRole.QUERY);
    governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    scope.close();
  }

  /** The manifest entry of the fixture database. */
  static Map<?, ?> entry() {
    Map<?, ?> manifest = (Map<?, ?>) NodeScanFixtures.manifest();
    return (Map<?, ?>) ((Map<?, ?>) manifest.get("databases")).get(DATABASE);
  }

  /** The first row of every string segment, in segment order. */
  static List<Long> segmentStarts() {
    List<Long> starts = new ArrayList<>();
    for (Object segment : (List<?>) entry().get("stringSegments")) {
      starts.add(((Number) ((Map<?, ?>) segment).get("startRow")).longValue());
    }
    return starts;
  }

  /** Native values by id over every captured boundary window ({@code null} marks NULL). */
  private static Map<Long, String> windowValues() {
    Map<Long, String> values = new HashMap<>();
    for (Object captureObject : (List<?>) entry().get("captures")) {
      Map<?, ?> capture = (Map<?, ?>) captureObject;
      if (!capture.containsKey("window")) {
        continue;
      }
      NodeScanFixtures.Capture rows =
          NodeScanFixtures.capture(String.valueOf(capture.get("normalizedFile")));
      for (String[] row : rows.rows()) {
        long id = Long.parseLong(row[1]);
        assertEquals("0:" + id, row[0], "captured rows keep offset == id");
        values.put(id, row[2]);
      }
    }
    return values;
  }

  private DataChunk chunkFor(NodeTableScanState scan) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              scan.vectorLayouts().get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  private static String utf8(ValueVector vector, int row) {
    return new String(vector.utf8Bytes(row).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8);
  }

  private static String valueOrNull(ValueVector vector, int row) {
    return vector.isNull(row) ? null : utf8(vector, row);
  }

  @Test
  void fixtureColumnHasSeveralSegments() {
    List<Long> starts = segmentStarts();
    assertTrue(starts.size() >= 3, "segments " + starts);
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DATABASE, TABLE)) {
      StorageMetadata.ColumnChunk chunk = stringChunk(opened);
      assertEquals(starts.size(), chunk.segments().size());
      long start = 0;
      for (int i = 0; i < starts.size(); i++) {
        assertEquals(starts.get(i), start);
        start += chunk.segments().get(i).numValues();
      }
      assertEquals(opened.table().cardinality(), start);
    }
  }

  @Test
  void fullScanMatchesTheNativeChecksum() throws NoSuchAlgorithmException {
    Map<?, ?> checksum = (Map<?, ?>) entry().get("valuesChecksum");
    String before = NodeScanFixtures.sha256(NodeScanFixtures.db(DATABASE));
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    ByteBuffer length = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
    long rows = 0;
    long nulls = 0;
    long nonNullBytes = 0;
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DATABASE, TABLE);
        NodeTableScanState scan =
            TestReads.scan(
                opened.table(), List.of(NodeTable.INTERNAL_ID_COLUMN_ID, 0, STRING_COLUMN))) {
      DataChunk chunk = chunkFor(scan);
      try {
        while (scan.next(chunk)) {
          for (int i = 0; i < chunk.rowCount(); i++) {
            InternalId id = chunk.vector(0).getId(i);
            assertEquals(rows, id.offset());
            assertEquals(rows, chunk.vector(1).getLong(i));
            ValueVector strings = chunk.vector(2);
            if (strings.isNull(i)) {
              digest.update((byte) 0);
              nulls++;
            } else {
              byte[] bytes = strings.utf8Bytes(i).toArray(ValueLayout.JAVA_BYTE);
              digest.update((byte) 1);
              digest.update(length.clear().putInt(bytes.length).array());
              digest.update(bytes);
              nonNullBytes += bytes.length;
            }
            rows++;
          }
        }
      } finally {
        chunk.close();
      }
    }
    assertEquals(((Number) checksum.get("rows")).longValue(), rows);
    assertEquals(((Number) checksum.get("nullCount")).longValue(), nulls);
    assertEquals(((Number) checksum.get("nonNullBytes")).longValue(), nonNullBytes);
    assertEquals(checksum.get("sha256"), HexFormat.of().formatHex(digest.digest()));
    assertEquals(before, NodeScanFixtures.sha256(NodeScanFixtures.db(DATABASE)));
  }

  @Test
  void morselCrossingEachBoundaryMatchesTheCapturedWindow() {
    Map<Long, String> expected = windowValues();
    int vector = Limits.DEFAULT_VECTOR_CAPACITY;
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DATABASE, TABLE);
        NodeTableScanState scan =
            TestReads.scan(
                opened.table(), List.of(NodeTable.INTERNAL_ID_COLUMN_ID, STRING_COLUMN))) {
      long rows = opened.table().cardinality();
      DataChunk chunk = chunkFor(scan);
      try {
        for (long boundary : segmentStarts().subList(1, segmentStarts().size())) {
          long start = boundary / vector * vector;
          scan.openRange(start, Math.min(rows, start + vector));
          assertTrue(scan.next(chunk));
          int before = 0;
          int after = 0;
          for (int i = 0; i < chunk.rowCount(); i++) {
            long id = chunk.vector(0).getId(i).offset();
            if (!expected.containsKey(id)) {
              continue;
            }
            assertEquals(expected.get(id), valueOrNull(chunk.vector(1), i), "id " + id);
            if (id < boundary) {
              before++;
            } else {
              after++;
            }
          }
          assertTrue(before > 0 && after > 0, "morsel at " + start + " spans " + boundary);
          assertFalse(scan.next(chunk));
        }
      } finally {
        chunk.close();
      }
    }
  }

  @Test
  void semiMaskAcrossBoundariesEmitsExactlyTheSelectedRows() {
    Map<Long, String> expected = windowValues();
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DATABASE, TABLE)) {
      NodeTable table = opened.table();
      TreeSet<Long> maskedIds = new TreeSet<>();
      for (long boundary : segmentStarts().subList(1, segmentStarts().size())) {
        // Scattered rows on both sides (sparse dictionary ranges) plus a dense run around the
        // boundary (one offset window per segment run).
        for (long delta : new long[] {-1000, -333, -97, 5, 64, 511}) {
          maskedIds.add(boundary + delta);
        }
        for (long id = boundary - 40; id < boundary + 40; id++) {
          maskedIds.add(id);
        }
      }
      List<Long> masked = new ArrayList<>(maskedIds);
      SemiMask mask = TestSemiMasks.create(table.cardinality() - 1);
      for (long id : masked) {
        mask.mask(id);
      }
      mask.enable();
      try (NodeTableScanState scan =
          TestReads.scan(
              table,
              List.of(NodeTable.INTERNAL_ID_COLUMN_ID, STRING_COLUMN),
              new HashMap<>(),
              mask)) {
        DataChunk chunk = chunkFor(scan);
        int emitted = 0;
        try {
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              long id = chunk.vector(0).getId(i).offset();
              assertEquals(masked.get(emitted), id);
              assertTrue(expected.containsKey(id), "mask row " + id + " lies in a window");
              assertEquals(expected.get(id), valueOrNull(chunk.vector(1), i), "id " + id);
              emitted++;
            }
          }
        } finally {
          chunk.close();
        }
        assertEquals(masked.size(), emitted);
      }
    }
  }

  @Test
  void selectionAcrossBoundariesDecodesExactlyTheSelectedPositions() {
    Map<Long, String> expected = windowValues();
    List<Long> starts = segmentStarts();
    List<Integer> selected = new ArrayList<>();
    for (long boundary : starts.subList(1, starts.size())) {
      for (long delta : new long[] {-1024, -700, -2, -1, 0, 1, 3, 900, 1023}) {
        selected.add((int) (boundary + delta));
      }
    }
    int[] positions = new int[selected.size()];
    for (int i = 0; i < positions.length; i++) {
      positions[i] = selected.get(i);
    }
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DATABASE, TABLE)) {
      ScanMetrics metrics = new ScanMetrics();
      DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try (PagePins frames = opened.cache().openPins(8, metrics);
          DecodeScratch scratch = new DecodeScratch(governor, scope)) {
        Column column = openStringColumn(opened, stringChunk(opened), frames, scratch, metrics);
        ValueVector output =
            ValueVector.allocate(column.layout(), chunk.capacity(), chunk.state(), governor, scope);
        chunk.setVector(0, output);
        column.scan(positions, positions.length, output);
        for (int i = 0; i < positions.length; i++) {
          assertEquals(
              expected.get((long) positions[i]), valueOrNull(output, i), "id " + positions[i]);
        }
        assertEquals(0, frames.outstandingPins());
      } finally {
        chunk.close();
      }
    }
  }

  @Test
  void dictionaryBytesAreCopiedOnce() {
    Map<?, ?> checksum = (Map<?, ?>) entry().get("valuesChecksum");
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DATABASE, TABLE);
        NodeTableScanState scan = TestReads.scan(opened.table(), List.of(STRING_COLUMN))) {
      DataChunk chunk = chunkFor(scan);
      long emittedBytes = 0;
      try {
        while (scan.next(chunk)) {
          for (int i = 0; i < chunk.rowCount(); i++) {
            if (!chunk.vector(0).isNull(i)) {
              emittedBytes += chunk.vector(0).utf8Bytes(i).byteSize();
            }
          }
        }
      } finally {
        chunk.close();
      }
      assertEquals(((Number) checksum.get("nonNullBytes")).longValue(), emittedBytes);
      assertEquals(emittedBytes, scan.metrics().bytesCopied(CopyReason.DECODE));
    }
  }

  @Test
  void segmentWithoutDictionaryFailsAtOpen() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DATABASE, TABLE)) {
      StorageMetadata.ColumnChunk chunk = stringChunk(opened);
      StorageMetadata.ColumnChunkData later = chunk.segments().get(1);
      StorageMetadata.ColumnChunkData withoutDictionary =
          new StorageMetadata.ColumnChunkData(
              later.dataType(),
              later.metadata(),
              later.enableCompression(),
              later.nullData(),
              null,
              later.listData(),
              later.structChildren(),
              later.sourceLocation());
      FormatException failure =
          assertThrows(
              FormatException.class,
              () -> openWithoutFrames(opened, replaceSegment(chunk, 1, withoutDictionary)));
      assertTrue(failure.getMessage().startsWith("ms column s segment 1"), failure.getMessage());
      assertTrue(failure.getMessage().contains("carries no dictionary"), failure.getMessage());
    }
  }

  @Test
  void indexCountDisagreeingWithItsSegmentFailsAtOpen() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DATABASE, TABLE)) {
      StorageMetadata.ColumnChunk chunk = stringChunk(opened);
      StorageMetadata.ColumnChunkData later = chunk.segments().get(1);
      StorageMetadata.StringChunkData strings = later.stringData();
      StorageMetadata.ColumnChunkData index = strings.indexChunk();
      StorageMetadata.ColumnChunkMetadata shorter =
          new StorageMetadata.ColumnChunkMetadata(
              index.metadata().pageRange(),
              index.numValues() - 1,
              index.metadata().compression(),
              index.metadata().sourceLocation());
      StorageMetadata.ColumnChunkData shortIndex =
          new StorageMetadata.ColumnChunkData(
              index.dataType(),
              shorter,
              index.enableCompression(),
              index.nullData(),
              null,
              null,
              List.of(),
              index.sourceLocation());
      StorageMetadata.ColumnChunkData mismatched =
          new StorageMetadata.ColumnChunkData(
              later.dataType(),
              later.metadata(),
              later.enableCompression(),
              later.nullData(),
              new StorageMetadata.StringChunkData(
                  shortIndex, strings.dictionaryOffsetChunk(), strings.dictionaryDataChunk()),
              later.listData(),
              later.structChildren(),
              later.sourceLocation());
      FormatException failure =
          assertThrows(
              FormatException.class,
              () -> openWithoutFrames(opened, replaceSegment(chunk, 1, mismatched)));
      assertTrue(failure.getMessage().startsWith("ms column s segment 1"), failure.getMessage());
      assertTrue(
          failure.getMessage().contains("index sub-chunk declares " + (later.numValues() - 1)),
          failure.getMessage());
    }
  }

  @Test
  void unchangedMetadataOpensWithoutFrames() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DATABASE, TABLE)) {
      // The same open path the negative shapes take succeeds on the native metadata, so the
      // rejections above come from the changed field, and open itself reads no page.
      Column column = openWithoutFrames(opened, stringChunk(opened));
      assertEquals(opened.table().cardinality(), column.numRows());
      assertNull(column.mergedMin());
    }
  }

  static StorageMetadata.ColumnChunk stringChunk(NodeScanFixtures.Opened opened) {
    return opened.storage().nodeGroups().get(0).checkpointed().body().chunks().get(STRING_COLUMN);
  }

  private static StorageMetadata.ColumnChunk replaceSegment(
      StorageMetadata.ColumnChunk chunk, int index, StorageMetadata.ColumnChunkData segment) {
    List<StorageMetadata.ColumnChunkData> segments = new ArrayList<>(chunk.segments());
    segments.set(index, segment);
    return new StorageMetadata.ColumnChunk(
        chunk.enableCompression(), segments, chunk.sourceLocation());
  }

  private Column openWithoutFrames(
      NodeScanFixtures.Opened opened, StorageMetadata.ColumnChunk chunk) {
    // No frames: any page read during open would fail with a NullPointerException instead.
    try (DecodeScratch scratch = new DecodeScratch(governor, scope)) {
      return openStringColumn(opened, chunk, null, scratch, new ScanMetrics());
    }
  }

  private static Column openStringColumn(
      NodeScanFixtures.Opened opened,
      StorageMetadata.ColumnChunk chunk,
      PagePins frames,
      DecodeScratch scratch,
      ScanMetrics metrics) {
    NodeTable table = opened.table();
    return Column.open(
        table.tableName(),
        STRING_COLUMN,
        table.columnName(STRING_COLUMN),
        table.columnType(STRING_COLUMN),
        chunk,
        frames,
        scratch,
        table.cardinality(),
        metrics);
  }
}
