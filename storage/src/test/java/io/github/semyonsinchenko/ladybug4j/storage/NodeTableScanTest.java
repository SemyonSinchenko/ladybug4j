package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.ColumnChunk;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Scan-surface tests over synthetic node tables: geometry validation before any page read, morsel
 * iteration across all boundaries, the projection contract, and decode counters.
 */
class NodeTableScanTest {

  @TempDir Path tempDir;

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("scan-test", ScopeRole.QUERY);
    governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    scope.close();
  }

  private DataChunk chunkFor(NodeTableScanState scan) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    List<VectorLayout> layouts = scan.vectorLayouts();
    for (int slot = 0; slot < layouts.size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              layouts.get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  private static String utf8(ValueVector vector, int row) {
    MemorySegment bytes = vector.utf8Bytes(row);
    return new String(bytes.toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8);
  }

  @Test
  void fullProjectionMatchesAuthoredValuesAcrossAllBoundaries() {
    int rows = 5000;
    long[] ages = new long[rows];
    boolean[] ageNulls = new boolean[rows];
    long[] ids = new long[rows];
    for (int i = 0; i < rows; i++) {
      ages[i] = 20 + (i % 80);
      ageNulls[i] = i % 97 == 0;
      ids[i] = 1_000_000L + i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("people")
            .column(
                "age",
                SyntheticScanTable.INT64_TYPE,
                ages,
                ageNulls,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .column(
                "id",
                SyntheticScanTable.INT64_TYPE,
                ids,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      assertEquals(5000, table.cardinality());
      try (NodeTableScanState scan =
          TestReads.scan(table, List.of(NodeTable.INTERNAL_ID_COLUMN_ID, 0, 1))) {
        long[] firstScanCounters = drainAndVerify(scan, ages, ageNulls, ids);
        TestPageCaches.coldStart(opened.cache());
        try (NodeTableScanState second =
            TestReads.scan(table, List.of(NodeTable.INTERNAL_ID_COLUMN_ID, 0, 1))) {
          DataChunk chunk = chunkFor(second);
          while (second.next(chunk)) {
            // drain
          }
          chunk.close();
          // Two identical cold-start scans over one fixture report identical counters.
          assertEquals(second.metrics().snapshot(), scan.metrics().snapshot());
        }
      }
    }
  }

  private long[] drainAndVerify(
      NodeTableScanState scan, long[] ages, boolean[] ageNulls, long[] ids) {
    DataChunk chunk = chunkFor(scan);
    long row = 0;
    try {
      while (scan.next(chunk)) {
        int count = chunk.rowCount();
        assertTrue(count > 0 && count <= Limits.DEFAULT_VECTOR_CAPACITY);
        ValueVector idVector = chunk.vector(0);
        ValueVector ageVector = chunk.vector(1);
        ValueVector id2Vector = chunk.vector(2);
        for (int i = 0; i < count; i++) {
          InternalId id = idVector.getId(i);
          assertEquals(0L, id.tableId());
          assertEquals(row, id.offset());
          if (ageNulls[(int) row]) {
            assertTrue(ageVector.isNull(i));
          } else {
            assertFalse(ageVector.isNull(i));
            assertEquals(ages[(int) row], ageVector.getLong(i));
          }
          assertEquals(ids[(int) row], id2Vector.getLong(i));
          row++;
        }
      }
    } finally {
      chunk.close();
    }
    assertEquals(ages.length, row);
    return new long[] {scan.metrics().pagesRead(), scan.metrics().valuesDecoded()};
  }

  @Test
  void morselsSpanExactlyOneVectorCapacity() {
    int rows = 3 * 2048 + 17;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("wide")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0))) {
        DataChunk chunk = chunkFor(scan);
        int morsels = 0;
        long expected = 0;
        try {
          while (scan.next(chunk)) {
            morsels++;
            int expectedSize = Math.min(2048, rows - (morsels - 1) * 2048);
            assertEquals(expectedSize, chunk.rowCount());
            for (int i = 0; i < chunk.rowCount(); i++) {
              assertEquals(expected++, chunk.vector(0).getLong(i));
            }
          }
        } finally {
          chunk.close();
        }
        assertEquals(4, morsels);
        assertEquals(rows, expected);
      }
    }
  }

  @Test
  void ascendingIdsContinueAcrossNodeGroupBoundaries() {
    int rows = NativeFormat.NODE_GROUP_SIZE + 2048 + 5;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("twogroups")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      assertEquals(2, table.nodeGroups().numGroups());
      try (NodeTableScanState scan =
          TestReads.scan(table, List.of(NodeTable.INTERNAL_ID_COLUMN_ID, 0))) {
        DataChunk chunk = chunkFor(scan);
        long row = 0;
        try {
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              InternalId id = chunk.vector(0).getId(i);
              assertEquals(0L, id.tableId());
              assertEquals(row, id.offset());
              assertEquals(values[(int) row], chunk.vector(1).getLong(i));
              row++;
            }
          }
        } finally {
          chunk.close();
        }
        assertEquals(rows, row);
      }
    }
  }

  @Test
  void emptyTableEmitsNoMorsels() {
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("empty")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                new long[0],
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      assertEquals(0, table.cardinality());
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0))) {
        DataChunk chunk = chunkFor(scan);
        try {
          assertFalse(scan.next(chunk));
        } finally {
          chunk.close();
        }
      }
    }
  }

  @Test
  void declaredRowRangeClampsTailMorsels() {
    int rows = 2050;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("tail")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0))) {
        DataChunk chunk = chunkFor(scan);
        try {
          assertTrue(scan.next(chunk));
          assertEquals(2048, chunk.rowCount());
          assertTrue(scan.next(chunk));
          assertEquals(2, chunk.rowCount());
          assertFalse(scan.next(chunk));
        } finally {
          chunk.close();
        }
      }
    }
  }

  @Test
  void partialProjectionReadsOnlyProjectedPages() {
    int rows = 100;
    long[] projected = new long[rows];
    long[] unprojected = new long[rows];
    for (int i = 0; i < rows; i++) {
      projected[i] = i;
      unprojected[i] = -i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("partial")
            .column(
                "a",
                SyntheticScanTable.INT64_TYPE,
                unprojected,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .column(
                "b",
                SyntheticScanTable.INT64_TYPE,
                projected,
                null,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(1))) {
        DataChunk chunk = chunkFor(scan);
        try {
          assertTrue(scan.next(chunk));
          assertEquals(rows, chunk.rowCount());
          for (int i = 0; i < rows; i++) {
            assertEquals(projected[i], chunk.vector(0).getLong(i));
          }
          assertFalse(scan.next(chunk));
        } finally {
          chunk.close();
        }
        // Column a (one uncompressed page) was never read; only column b's single packed page.
        assertEquals(1, scan.metrics().pagesRead());
        assertEquals(rows, scan.metrics().valuesDecoded());
      }
    }
  }

  @Test
  void corruptGeometryFailsBeforeAnyPageRead() throws java.io.IOException {
    int rows = 10;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("corrupt")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      byte[] before = java.nio.file.Files.readAllBytes(opened.path());
      // A page range past the file geometry fails at open, before any page is read.
      StorageMetadata.NodeGroupMetadata group = opened.storage().nodeGroups().get(0);
      ColumnChunk chunk = group.checkpointed().body().chunks().get(0);
      StorageMetadata.ColumnChunkData segment = chunk.segments().get(0);
      PageRange pastFile = new PageRange(segment.metadata().pageRange().startPageIdx(), 1000);
      StorageMetadata.ColumnChunkData brokenSegment =
          new StorageMetadata.ColumnChunkData(
              segment.dataType(),
              new StorageMetadata.ColumnChunkMetadata(
                  pastFile,
                  segment.metadata().numValues(),
                  segment.metadata().compression(),
                  segment.metadata().sourceLocation()),
              segment.enableCompression(),
              segment.nullData(),
              segment.stringData(),
              segment.listData(),
              segment.structChildren(),
              segment.sourceLocation());
      StorageMetadata.ColumnChunk brokenChunk =
          new StorageMetadata.ColumnChunk(
              chunk.enableCompression(), List.of(brokenSegment), chunk.sourceLocation());
      StorageMetadata.ChunkedGroupBody brokenBody =
          new StorageMetadata.ChunkedGroupBody(
              List.of(brokenChunk),
              group.checkpointed().body().startRowIdx(),
              group.checkpointed().body().versions());
      StorageMetadata.NodeGroupMetadata brokenGroup =
          new StorageMetadata.NodeGroupMetadata(
              group.groupIndex(),
              group.enableCompression(),
              group.formatCode(),
              new StorageMetadata.ChunkedGroupMetadata(List.of(), List.of(), brokenBody),
              group.sourceLocation());
      StorageMetadata.NodeTableStorage brokenStorage =
          new StorageMetadata.NodeTableStorage(
              opened.storage().tableId(),
              List.of(brokenGroup),
              opened.storage().stats(),
              opened.storage().indexes(),
              opened.storage().sourceLocation());
      assertThrows(
          FormatException.class,
          () -> NodeTable.open(opened.entry(), brokenStorage, opened.cache()));
      byte[] after = java.nio.file.Files.readAllBytes(opened.path());
      assertTrue(java.util.Arrays.equals(before, after), "a failing open must not mutate the file");
    }
  }

  @Test
  void mismatchedSegmentSumsFailAtOpen() throws java.io.IOException {
    int rows = 10;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("sums")
            .column(
                "a",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .column(
                "b",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      // Truncate column b's segment value count so the two columns disagree.
      StorageMetadata.NodeGroupMetadata group = opened.storage().nodeGroups().get(0);
      ColumnChunk chunkB = group.checkpointed().body().chunks().get(1);
      StorageMetadata.ColumnChunkData segment = chunkB.segments().get(0);
      StorageMetadata.ColumnChunkData truncated =
          new StorageMetadata.ColumnChunkData(
              segment.dataType(),
              new StorageMetadata.ColumnChunkMetadata(
                  segment.metadata().pageRange(),
                  segment.metadata().numValues() - 1,
                  segment.metadata().compression(),
                  segment.metadata().sourceLocation()),
              segment.enableCompression(),
              segment.nullData(),
              segment.stringData(),
              segment.listData(),
              segment.structChildren(),
              segment.sourceLocation());
      StorageMetadata.ChunkedGroupBody brokenBody =
          new StorageMetadata.ChunkedGroupBody(
              List.of(
                  chunkOf(opened, 0),
                  new StorageMetadata.ColumnChunk(
                      chunkB.enableCompression(), List.of(truncated), chunkB.sourceLocation())),
              group.checkpointed().body().startRowIdx(),
              group.checkpointed().body().versions());
      StorageMetadata.NodeGroupMetadata brokenGroup =
          new StorageMetadata.NodeGroupMetadata(
              group.groupIndex(),
              group.enableCompression(),
              group.formatCode(),
              new StorageMetadata.ChunkedGroupMetadata(List.of(), List.of(), brokenBody),
              group.sourceLocation());
      StorageMetadata.NodeTableStorage brokenStorage =
          new StorageMetadata.NodeTableStorage(
              opened.storage().tableId(),
              List.of(brokenGroup),
              opened.storage().stats(),
              opened.storage().indexes(),
              opened.storage().sourceLocation());
      assertThrows(
          FormatException.class,
          () -> NodeTable.open(opened.entry(), brokenStorage, opened.cache()));
    }
  }

  private static ColumnChunk chunkOf(SyntheticScanTable.Opened opened, int columnId) {
    return opened.storage().nodeGroups().get(0).checkpointed().body().chunks().get(columnId);
  }

  @Test
  void unsupportedColumnTypeFailsAtScanOpen() {
    long[] values = {1, 2, 3};
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("unsupported")
            .column(
                "t",
                SyntheticScanTable.UNSUPPORTED_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      assertThrows(UnsupportedFeatureException.class, () -> TestReads.scan(table, List.of(0)));
    }
  }

  @Test
  void csrNodeGroupsFailWithTheStablePlaceholderDiagnostic() {
    long[] values = {1, 2, 3};
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("csr")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    // Rebuild the storage section with the CSR format code; the group must refuse before pages.
    StorageMetadata.NodeGroupMetadata group = opened.storage().nodeGroups().get(0);
    StorageMetadata.NodeGroupMetadata csrGroup =
        new StorageMetadata.NodeGroupMetadata(
            group.groupIndex(),
            group.enableCompression(),
            1, // native NodeGroupDataFormat::CSR
            group.checkpointed(),
            group.sourceLocation());
    StorageMetadata.NodeTableStorage storage =
        new StorageMetadata.NodeTableStorage(
            opened.storage().tableId(),
            List.of(csrGroup),
            opened.storage().stats(),
            opened.storage().indexes(),
            opened.storage().sourceLocation());
    try (PageFile file = opened.file();
        opened) {
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () -> NodeTable.open(opened.entry(), storage, opened.cache()));
      assertEquals("LBJ-storage-csr-group", failure.diagnosticId());
    }
  }

  @Test
  void unsupportedPhysicalPairingsFailAtScanOpen() {
    long[] values = {1, 2, 3};
    // A POINTER logical type is declared in the catalog only, so it has no decodable value body.
    LogicalTypeFrame uuid =
        new LogicalTypeFrame(
            new SerializedLogicalType(
                LogicalTypeId.POINTER.nativeCode(), PhysicalTypeId.INT128.nativeCode(), 0),
            LogicalType.of(LogicalTypeId.POINTER));
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("uuid")
            .column("v", uuid, values, null, SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      UnsupportedFeatureException failure =
          assertThrows(UnsupportedFeatureException.class, () -> TestReads.scan(table, List.of(0)));
      assertEquals("LBJ-storage-node-table", failure.diagnosticId());
    }
  }

  @Test
  void unknownAndDuplicateProjectionsAreRejected() {
    long[] values = {1, 2, 3};
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("projection")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      assertThrows(FormatException.class, () -> TestReads.scan(table, List.of()));
      assertThrows(FormatException.class, () -> TestReads.scan(table, List.of(7)));
      assertThrows(FormatException.class, () -> TestReads.scan(table, List.of(0, 0)));
      assertThrows(
          FormatException.class,
          () -> TestReads.scan(table, List.of(0, NodeTable.INTERNAL_ID_COLUMN_ID, 0)));
    }
  }

  @Test
  void constantAndUncompressedAndBooleanColumnsDecode() {
    int rows = 500;
    long[] constant = new long[rows];
    long[] raw = new long[rows];
    long[] flags = new long[rows];
    boolean[] flagNulls = new boolean[rows];
    for (int i = 0; i < rows; i++) {
      constant[i] = 42;
      raw[i] = 9_000 - i;
      flags[i] = i % 3 == 0 ? 1 : 0;
      flagNulls[i] = i % 50 == 0;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("codecs")
            .column(
                "c",
                SyntheticScanTable.INT64_TYPE,
                constant,
                null,
                SyntheticScanTable.SegmentCodec.CONSTANT)
            .column(
                "r",
                SyntheticScanTable.INT64_TYPE,
                raw,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .column(
                "f",
                SyntheticScanTable.BOOL_TYPE,
                flags,
                flagNulls,
                SyntheticScanTable.SegmentCodec.BOOLEAN_BITPACKED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0, 1, 2))) {
        DataChunk chunk = chunkFor(scan);
        int seen = 0;
        try {
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              assertEquals(42, chunk.vector(0).getLong(i));
              assertEquals(raw[seen + i], chunk.vector(1).getLong(i));
              if (flagNulls[seen + i]) {
                assertTrue(chunk.vector(2).isNull(i));
              } else {
                assertEquals(flags[seen + i] != 0, chunk.vector(2).getBoolean(i));
              }
            }
            seen += chunk.rowCount();
          }
        } finally {
          chunk.close();
        }
        assertEquals(rows, seen);
        // Constant occupies zero pages; the raw page, the flag page, and the flag null page were
        // read.
        assertEquals(3, scan.metrics().pagesRead());
      }
    }
  }

  @Test
  void dateColumnsDecodeAsInt32DayCounts() {
    long[] days = {0, 1, -1, 19723, -20000};
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("dates")
            .column(
                "d",
                SyntheticScanTable.DATE_TYPE,
                days,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0))) {
        DataChunk chunk = chunkFor(scan);
        try {
          assertTrue(scan.next(chunk));
          assertEquals(days.length, chunk.rowCount());
          for (int i = 0; i < days.length; i++) {
            assertEquals(days[i], chunk.vector(0).getInt(i));
          }
          assertFalse(scan.next(chunk));
        } finally {
          chunk.close();
        }
      }
    }
  }

  @Test
  void stringColumnsDecodeByteExactAcrossNodeGroups() {
    int rows = NativeFormat.NODE_GROUP_SIZE + 3000;
    long[] encoded = new long[rows];
    String[] expected = new String[rows];
    boolean[] nulls = new boolean[rows];
    for (int i = 0; i < rows; i++) {
      expected[i] = (i % 7 == 0) ? null : ("s" + (i % 100));
      nulls[i] = expected[i] == null;
      encoded[i] = nulls[i] ? 0 : SyntheticScanTable.encodeString(expected[i]);
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("strings")
            .column(
                "s",
                SyntheticScanTable.STRING_TYPE,
                encoded,
                nulls,
                SyntheticScanTable.SegmentCodec.DICTIONARY)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0))) {
        DataChunk chunk = chunkFor(scan);
        int seen = 0;
        try {
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              if (nulls[seen + i]) {
                assertTrue(chunk.vector(0).isNull(i));
              } else {
                assertFalse(chunk.vector(0).isNull(i));
                assertEquals(expected[seen + i], utf8(chunk.vector(0), i));
              }
            }
            seen += chunk.rowCount();
          }
        } finally {
          chunk.close();
        }
        assertEquals(rows, seen);
      }
    }
  }

  @Test
  void nonNativeNodeTableStorageIsRefusedBeforeAnyPageIsRead(@TempDir Path tempDir) {
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("external")
            .column(
                "id",
                SyntheticScanTable.INT64_TYPE,
                new long[] {1, 2},
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try {
      CatalogEntry.NodeTablePayload nativePayload =
          (CatalogEntry.NodeTablePayload) opened.entry().payload();
      long loadsBefore = opened.cache().status().loads();
      for (int format : new int[] {1, 2}) {
        CatalogEntry.NodeTablePayload external =
            new CatalogEntry.NodeTablePayload(
                "",
                nativePayload.properties(),
                nativePayload.primaryKeyName(),
                nativePayload.sortedByProperties(),
                nativePayload.csr(),
                nativePayload.csrChangeEpoch(),
                "data.lance",
                format,
                null,
                null);
        CatalogEntry entry =
            new CatalogEntry(
                opened.entry().nativeTag(),
                opened.entry().kind(),
                opened.entry().name(),
                opened.entry().oid(),
                opened.entry().hasParent(),
                opened.entry().sourceOffset(),
                external);
        UnsupportedFeatureException failure =
            assertThrows(
                UnsupportedFeatureException.class,
                () -> NodeTable.open(entry, opened.storage(), opened.cache()));
        assertTrue(
            failure
                .getMessage()
                .contains(CatalogEntry.storageFormatName(format) + ") is not a native column read"),
            failure.getMessage());
      }
      assertEquals(loadsBefore, opened.cache().status().loads());
    } finally {
      opened.close();
    }
  }
}
