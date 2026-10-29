package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.processor.CollectedTable;
import io.github.semyonsinchenko.ladybug4j.processor.CollectedTables;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.CDataDictionaryProvider;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The result export core over in-memory collected tables: the type mapping, the token lifetime of
 * {@link ExportedResult}, the batches of {@link ResultStreamReader} round-tripped through Arrow
 * Java's C Data importer, the one counted Boolean copy, and the per-batch allocation budget.
 */
class ArrowExportTest {

  private static final List<String> MIXED_NAMES =
      List.of("i64", "i32", "date", "flag", "text", "id");
  private static final List<LogicalTypeId> MIXED_TYPES =
      List.of(
          LogicalTypeId.INT64,
          LogicalTypeId.INT32,
          LogicalTypeId.DATE,
          LogicalTypeId.BOOL,
          LogicalTypeId.STRING,
          LogicalTypeId.INTERNAL_ID);

  private MemoryManager memory;
  private MemoryGovernor rowsGovernor;
  private long exportAllocatorBaseline;

  @BeforeEach
  void openBudget() {
    memory = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(5));
    rowsGovernor =
        MemoryGovernor.child(
            memory,
            MemoryPool.CLIENT_RESULTS,
            "result test",
            1L << 30,
            0,
            new io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics());
    exportAllocatorBaseline = ArrowExport.allocator().getAllocatedMemory();
  }

  @AfterEach
  void everythingReturned() {
    rowsGovernor.close();
    assertEquals(0, memory.releaseFailures(), "no release failed");
    assertEquals(
        exportAllocatorBaseline,
        ArrowExport.allocator().getAllocatedMemory(),
        "the export allocator returned to its baseline");
    assertEquals(List.of(), memory.close(), "every holder returned its bytes");
  }

  /** A mixed row {@code i} of a worker table; every seventh row has nulls. */
  private static List<Object[]> mixed(int rows, int seed) {
    Long[] longs = new Long[rows];
    Integer[] ints = new Integer[rows];
    Integer[] dates = new Integer[rows];
    Boolean[] flags = new Boolean[rows];
    String[] texts = new String[rows];
    InternalId[] ids = new InternalId[rows];
    for (int i = 0; i < rows; i++) {
      boolean isNull = (i + seed) % 7 == 3;
      longs[i] = isNull ? null : seed * 1_000_000L + i;
      ints[i] = isNull ? null : -i;
      dates[i] = isNull ? null : 18_000 + i % 400;
      flags[i] = isNull ? null : (i % 3 == 0);
      texts[i] = isNull ? null : (i % 5 == 0 ? "" : "s" + seed + "-" + i + "-é");
      ids[i] = isNull ? null : new InternalId(seed, i);
    }
    return List.of(longs, ints, dates, flags, texts, ids);
  }

  private CollectedTable collected(List<List<Object[]>> workers) {
    return CollectedTables.of(MIXED_NAMES, MIXED_TYPES, workers, rowsGovernor);
  }

  private ResultStreamReader stream(CollectedTable rows) {
    List<String> names = new ArrayList<>();
    List<LogicalTypeId> types = new ArrayList<>();
    for (int c = 0; c < rows.columnCount(); c++) {
      names.add(rows.columnName(c));
      types.add(rows.columnType(c));
    }
    return ArrowExport.resultStream(names, types, rows::publish, "export test", rows, memory);
  }

  /** Exports {@code reader} into a fresh consumer stream and commits it. */
  private static void export(ResultStreamReader reader, ArrowArrayStream stream) {
    Data.exportArrayStream(ArrowExport.allocator(), reader, stream);
    reader.export().commit();
  }

  // Mapping (task 3.2)

  @Test
  void theMixedSchemaHasTheSpecifiedFormats() throws IOException {
    CollectedTable rows = collected(List.of(mixed(3, 1)));
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        ArrowSchema schema = ArrowSchema.allocateNew(consumer)) {
      export(stream(rows), stream);
      stream.getSchema(schema);
      List<String> formats = new ArrayList<>();
      List<String> names = new ArrayList<>();
      try (CDataDictionaryProvider provider = new CDataDictionaryProvider()) {
        org.apache.arrow.vector.types.pojo.Schema imported =
            Data.importSchema(consumer, schema, provider);
        for (Field field : imported.getFields()) {
          names.add(field.getName());
          formats.add(format(field.getType()));
          assertTrue(field.isNullable());
        }
        Field id = imported.getFields().getLast();
        assertEquals(
            List.of("offset", "table"), id.getChildren().stream().map(Field::getName).toList());
        for (Field child : id.getChildren()) {
          assertEquals("l", format(child.getType()));
          assertFalse(child.isNullable());
        }
      }
      assertEquals(MIXED_NAMES, names);
      assertEquals(List.of("l", "i", "tdD", "b", "U", "+s"), formats);
      for (int c = 0; c < MIXED_TYPES.size(); c++) {
        assertEquals(formats.get(c), ArrowExport.mapping(MIXED_TYPES.get(c)).format());
      }
      stream.release();
    }
  }

  private static String format(ArrowType type) {
    return switch (type) {
      case ArrowType.Int integer -> integer.getBitWidth() == 64 ? "l" : "i";
      case ArrowType.Date _ -> "tdD";
      case ArrowType.Bool _ -> "b";
      case ArrowType.LargeUtf8 _ -> "U";
      case ArrowType.Struct _ -> "+s";
      default -> type.toString();
    };
  }

  @Test
  void anUnmappedTypeFailsBeforeAnythingIsAllocated() {
    for (LogicalTypeId type : LogicalTypeId.values()) {
      if (ArrowExport.mapping(type) != null) {
        continue;
      }
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () ->
                  ArrowExport.resultStream(
                      List.of("ok", "bad"),
                      List.of(LogicalTypeId.INT64, type),
                      () -> fail("published before the type check"),
                      "export test",
                      null,
                      memory));
      assertEquals("LBJ-main-arrow-export-type", failure.diagnosticId());
      assertTrue(failure.getMessage().contains(type.name()), failure.getMessage());
    }
    assertEquals(List.of("result test"), holderNames());
  }

  private List<String> holderNames() {
    List<String> names = new ArrayList<>();
    for (MemoryStatus.HolderStatus holder : memory.status().holders()) {
      names.add(holder.name());
    }
    return names;
  }

  // Lifetime (task 3.3)

  @Test
  void theSourceClosesOnceForEveryReleaseOrder() {
    int[][] orders = permutations(4);
    for (int[] order : orders) {
      AtomicInteger closes = new AtomicInteger();
      ExportedResult export = ArrowExport.open(memory, closes::incrementAndGet, "export order");
      PublicationRetain retain = export.allocate(64).retain();
      ArrowBuf[] views = {
        export.view(retain, 0, 8), export.view(retain, 8, 8), export.view(retain, 16, 48)
      };
      // Arrow keeps references of its own; the last one decides.
      ArrowBuf extra = views[2].getReferenceManager().retain(views[2], ArrowExport.allocator());
      extra.close();
      export.commit();
      for (int step = 0; step < order.length; step++) {
        assertEquals(0, closes.get(), "closed before the last release");
        assertFalse(export.isClosed());
        if (order[step] == 3) {
          export.streamReleased();
          export.streamReleased();
        } else {
          views[order[step]].close();
        }
      }
      assertEquals(1, closes.get(), "closed exactly once after the last release");
      assertTrue(export.isClosed());
    }
  }

  private static int[][] permutations(int n) {
    List<int[]> out = new ArrayList<>();
    permute(new int[n], new boolean[n], 0, out);
    return out.toArray(int[][]::new);
  }

  private static void permute(int[] prefix, boolean[] used, int depth, List<int[]> out) {
    if (depth == prefix.length) {
      out.add(prefix.clone());
      return;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (!used[i]) {
        used[i] = true;
        prefix[depth] = i;
        permute(prefix, used, depth + 1, out);
        used[i] = false;
      }
    }
  }

  @Test
  void aCloseFailureInACallbackIsCountedAndNeverThrown() {
    ExportedResult export =
        ArrowExport.open(
            memory,
            () -> {
              throw new IllegalStateException("injected close failure");
            },
            "export failing");
    PublicationRetain retain = export.allocate(8).retain();
    ArrowBuf view = export.view(retain, 0, 8);
    export.commit();
    export.streamReleased();
    view.close();
    assertTrue(export.isClosed());
    assertEquals(1, memory.releaseFailures());
    // The failure is the test's own; reset the expectation of the after-each check.
    memory = recount(memory);
  }

  /** A fresh budget for the after-each check, once {@code closed} has returned every byte. */
  private MemoryManager recount(MemoryManager closed) {
    assertEquals(List.of("result test"), holderNames());
    rowsGovernor.close();
    assertEquals(List.of(), closed.close());
    MemoryManager fresh = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(5));
    rowsGovernor =
        MemoryGovernor.child(
            fresh,
            MemoryPool.CLIENT_RESULTS,
            "result test",
            1L << 30,
            0,
            new io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics());
    return fresh;
  }

  @Test
  void anAbandonedExportLeavesTheSourceOpen() {
    AtomicInteger closes = new AtomicInteger();
    ExportedResult export = ArrowExport.open(memory, closes::incrementAndGet, "export abandoned");
    export.allocate(8);
    export.abandon(false);
    assertTrue(export.isClosed());
    assertEquals(0, closes.get());
    assertEquals(List.of("result test"), holderNames());
  }

  // Batches (task 3.4)

  @Test
  void everyMappedTypeRoundTripsAcrossWorkerTablesAndBatches() throws IOException {
    int big = ResultStreamReader.EXPORT_BATCH_ROWS + 100;
    CollectedTable rows = collected(List.of(mixed(70, 1), mixed(0, 2), mixed(big, 3), mixed(5, 4)));
    long expectedRows = 70 + big + 5;
    List<Integer> batchSizes = new ArrayList<>();
    List<Long> firstStringOffsets = new ArrayList<>();
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(rows), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        long row = 0;
        while (reader.loadNextBatch()) {
          batchSizes.add(root.getRowCount());
          firstStringOffsets.add(
              ((LargeVarCharVector) root.getVector("text")).getOffsetBuffer().getLong(0));
          for (int i = 0; i < root.getRowCount(); i++, row++) {
            assertRow(rows, row, root, i);
          }
        }
        assertEquals(expectedRows, row);
      }
    }
    assertEquals(List.of(70, ResultStreamReader.EXPORT_BATCH_ROWS, 100, 5), batchSizes);
    assertEquals(0L, firstStringOffsets.get(1));
    assertTrue(firstStringOffsets.get(2) > 0, "a batch not at row 0 keeps absolute offsets");
  }

  private static void assertRow(CollectedTable rows, long row, VectorSchemaRoot root, int i) {
    for (int c = 0; c < MIXED_TYPES.size(); c++) {
      FieldVector vector = root.getVector(c);
      String where = "row " + row + " column " + MIXED_NAMES.get(c);
      assertEquals(rows.isNull(row, c), vector.isNull(i), where);
      if (rows.isNull(row, c)) {
        continue;
      }
      switch (vector) {
        case BigIntVector longs -> assertEquals(rows.getLong(row, c), longs.get(i), where);
        case IntVector ints -> assertEquals(rows.getLong(row, c), ints.get(i), where);
        case DateDayVector dates -> assertEquals(rows.getLong(row, c), dates.get(i), where);
        case BitVector bits -> assertEquals(rows.getBoolean(row, c), bits.get(i) == 1, where);
        case LargeVarCharVector strings ->
            assertEquals(
                rows.getString(row, c), new String(strings.get(i), StandardCharsets.UTF_8), where);
        case StructVector struct -> {
          InternalId id = rows.getInternalId(row, c);
          assertEquals(id.offset(), ((BigIntVector) struct.getChild("offset")).get(i), where);
          assertEquals(id.tableId(), ((BigIntVector) struct.getChild("table")).get(i), where);
        }
        default -> fail("unexpected vector " + vector);
      }
    }
  }

  @Test
  void anEmptyResultYieldsTheSchemaAndThenTheEnd() throws IOException {
    CollectedTable rows = collected(List.of(mixed(0, 1)));
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(rows), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        assertEquals(MIXED_NAMES.size(), reader.getVectorSchemaRoot().getFieldVectors().size());
        assertFalse(reader.loadNextBatch());
      }
    }
  }

  @Test
  void anAllNullColumnImportsAsNulls() throws IOException {
    Object[][] columns = mixed(100, 1).toArray(Object[][]::new);
    columns[4] = new String[100];
    columns[0] = new Long[100];
    CollectedTable rows = collected(List.of(List.of(columns)));
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(rows), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        assertTrue(reader.loadNextBatch());
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        assertEquals(100, root.getVector("text").getNullCount());
        assertEquals(100, root.getVector("i64").getNullCount());
        for (int i = 0; i < 100; i++) {
          assertTrue(root.getVector("text").isNull(i));
          assertTrue(root.getVector("i64").isNull(i));
          assertRow(rows, i, root, i);
        }
        assertFalse(reader.loadNextBatch());
      }
    }
  }

  @Test
  void theValidityTailOfA70RowColumnIsZero() throws IOException {
    CollectedTable rows = collected(List.of(mixed(70, 1)));
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(rows), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        assertTrue(reader.loadNextBatch());
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        for (FieldVector vector : root.getFieldVectors()) {
          assertTrue(vector.getNullCount() > 0, vector.getName() + " has nulls");
          ArrowBuf validity = vector.getValidityBuffer();
          byte last = validity.getByte(70 / 8);
          assertEquals(0, (last & 0xFF) >>> (70 % 8), vector.getName() + " tail bits");
        }
        BitVector flags = (BitVector) root.getVector("flag");
        assertEquals(0, (flags.getDataBuffer().getByte(8) & 0xFF) >>> 6, "value bits tail");
      }
    }
  }

  @Test
  void bitsArePackedWordAtATime() {
    for (int rows : new int[] {0, 1, 7, 8, 9, 63, 64, 65, 200}) {
      try (var arena = java.lang.foreign.Arena.ofConfined()) {
        var bytes = arena.allocate(256);
        var bits = arena.allocate(32);
        boolean[] expected = new boolean[rows];
        for (int i = 0; i < rows; i++) {
          expected[i] = Integer.bitCount(i * 0x9E37_79B9) % 2 == 0;
          bytes.set(java.lang.foreign.ValueLayout.JAVA_BYTE, i, (byte) (expected[i] ? 1 : 0));
        }
        // Bytes past the rows must not leak into the bitmap.
        bytes.set(java.lang.foreign.ValueLayout.JAVA_BYTE, rows, (byte) 1);
        ArrowExport.packBits(bytes, bits, rows);
        for (int i = 0; i < 256; i++) {
          boolean bit =
              (bits.get(java.lang.foreign.ValueLayout.JAVA_BYTE, i >>> 3) >>> (i & 7) & 1) == 1;
          assertEquals(i < rows && expected[i], bit, rows + " rows, bit " + i);
        }
      }
    }
  }

  // Copies (task 3.5)

  @Test
  void theBooleanCopyIsCountedOnceAndEverythingElseIsAView() throws IOException {
    CollectedTable rows =
        collected(List.of(mixed(70, 1), mixed(ResultStreamReader.EXPORT_BATCH_ROWS + 3, 2)));
    long packed = (70 + 7) / 8 + (ResultStreamReader.EXPORT_BATCH_ROWS + 3 + 7) / 8;
    ResultStreamReader reader = stream(rows);
    ExportedResult export = reader.export();
    assertEquals(packed, export.metrics().snapshot().interopCopyBytes());
    Set<Long> resultAllocations = new HashSet<>();
    for (CollectedTable.PublishedTable table : rows.publish()) {
      for (PublicationRetain retain : table.retains()) {
        resultAllocations.add(retain.allocationId());
        retain.close();
      }
    }
    Set<Long> exportAllocations = new HashSet<>();
    for (PublicationRetain retain : export.retains()) {
      exportAllocations.add(retain.allocationId());
    }
    exportAllocations.removeAll(resultAllocations);
    assertEquals(
        2 * 2, exportAllocations.size(), "per worker table one packed bitmap and one ID bitmap");
    assertEquals(0, memory.status().exportInteropCopyBytes(), "reported once handed out");
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(reader, stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        while (imported.loadNextBatch()) {
          assertEquals(packed, export.metrics().snapshot().interopCopyBytes());
          assertEquals(packed, memory.status().exportInteropCopyBytes());
        }
      }
    }
    assertEquals(packed, export.metrics().snapshot().interopCopyBytes());
    MemoryStatus status = memory.status();
    assertEquals(packed, status.exportInteropCopyBytes());
    assertEquals(packed, status.exportCopiedBytes(), "the Boolean packing is the only copy");
  }

  @Test
  void anAbandonedExportReportsNoCopies() {
    CollectedTable rows = collected(List.of(mixed(70, 1)));
    stream(rows).export().abandon(false);
    assertEquals(0, memory.status().exportCopiedBytes());
    rows.close();
  }

  @Test
  void everyExportedBufferLiesInsideAResultOrExportBuffer() throws IOException {
    CollectedTable rows =
        collected(List.of(mixed(70, 1), mixed(ResultStreamReader.EXPORT_BATCH_ROWS + 3, 2)));
    ResultStreamReader reader = stream(rows);
    // The result's and the export's own allocations: never a page-cache frame or a mapped file.
    List<PublicationRetain> resultRetains = new ArrayList<>();
    for (CollectedTable.PublishedTable table : rows.publish()) {
      resultRetains.addAll(table.retains());
    }
    List<PublicationRetain> published = new ArrayList<>(resultRetains);
    published.addAll(reader.export().retains());
    List<long[]> owned = new ArrayList<>();
    for (PublicationRetain retain : published) {
      long start = retain.addressForDiagnostics();
      owned.add(new long[] {start, start + retain.buffer().capacity()});
    }
    int checked = 0;
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(reader, stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = imported.getVectorSchemaRoot();
        while (imported.loadNextBatch()) {
          List<FieldVector> vectors = new ArrayList<>(root.getFieldVectors());
          for (int v = 0; v < vectors.size(); v++) {
            FieldVector vector = vectors.get(v);
            vectors.addAll(vector.getChildrenFromFields());
            for (ArrowBuf buffer : vector.getFieldBuffers()) {
              if (buffer.capacity() > 0) {
                assertInside(owned, buffer, vector.getName());
                checked++;
              }
            }
          }
        }
      }
    }
    assertTrue(checked > 0);
    for (PublicationRetain retain : resultRetains) {
      retain.close();
    }
  }

  private static void assertInside(List<long[]> owned, ArrowBuf buffer, String vector) {
    long start = buffer.memoryAddress();
    long end = start + buffer.capacity();
    for (long[] range : owned) {
      if (start >= range[0] && end <= range[1]) {
        return;
      }
    }
    fail("a buffer of " + vector + " lies outside every result and export buffer");
  }

  @Test
  void int64StringAndIdExportsAreZeroCopy() throws IOException {
    List<String> names = List.of("i64", "text", "id");
    List<LogicalTypeId> types =
        List.of(LogicalTypeId.INT64, LogicalTypeId.STRING, LogicalTypeId.INTERNAL_ID);
    List<Object[]> all = mixed(ResultStreamReader.EXPORT_BATCH_ROWS + 9, 1);
    CollectedTable rows =
        CollectedTables.of(
            names, types, List.of(List.of(all.get(0), all.get(4), all.get(5))), rowsGovernor);
    List<CollectedTable.PublishedTable> published = rows.publish();
    CollectedTable.PublishedColumn longs = published.getFirst().columns().get(0);
    CollectedTable.PublishedColumn strings = published.getFirst().columns().get(1);
    CollectedTable.PublishedColumn ids = published.getFirst().columns().get(2);
    ResultStreamReader reader =
        ArrowExport.resultStream(names, types, rows::publish, "export zero copy", rows, memory);
    assertEquals(0, reader.export().metrics().snapshot().interopCopyBytes());
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(reader, stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = imported.getVectorSchemaRoot();
        long start = 0;
        while (imported.loadNextBatch()) {
          BigIntVector values = (BigIntVector) root.getVector("i64");
          assertEquals(
              longs.values().segment().address() + 8 * start,
              values.getDataBuffer().memoryAddress());
          assertEquals(
              longs.validity().segment().address() + start / 8,
              values.getValidityBuffer().memoryAddress());
          LargeVarCharVector text = (LargeVarCharVector) root.getVector("text");
          assertEquals(
              strings.offsets().segment().address() + 8 * start,
              text.getOffsetBuffer().memoryAddress());
          assertEquals(strings.bytes().segment().address(), text.getDataBuffer().memoryAddress());
          StructVector id = (StructVector) root.getVector("id");
          assertEquals(
              ids.offsets().segment().address() + 8 * start,
              ((BigIntVector) id.getChild("offset")).getDataBuffer().memoryAddress());
          assertEquals(
              ids.values().segment().address() + 8 * start,
              ((BigIntVector) id.getChild("table")).getDataBuffer().memoryAddress());
          start += root.getRowCount();
        }
        assertEquals(ResultStreamReader.EXPORT_BATCH_ROWS + 9, start);
      }
    }
    assertEquals(0, memory.status().exportCopiedBytes());
    for (CollectedTable.PublishedTable table : published) {
      for (PublicationRetain retain : table.retains()) {
        retain.close();
      }
    }
  }

  @Test
  void aDeniedReservationFailsWithTheManagedMemoryErrorAndKeepsTheResult() {
    MemoryManager tight = new MemoryManager(1L << 30, 64, Duration.ofSeconds(1));
    CollectedTable rows = collected(List.of(mixed(10_000, 1)));
    long held = rowsGovernor.outstandingBytes();
    AtomicInteger closes = new AtomicInteger();
    QueryExecutionException failure =
        assertThrows(
            QueryExecutionException.class,
            () ->
                ArrowExport.resultStream(
                    MIXED_NAMES,
                    MIXED_TYPES,
                    rows::publish,
                    "export denied",
                    closes::incrementAndGet,
                    tight));
    assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
    assertEquals(0, closes.get(), "the result stays with its caller");
    assertEquals(held, rowsGovernor.outstandingBytes(), "every publication retain was closed");
    assertEquals(List.of(), tight.close());
    assertEquals(10_000, rows.rowCount());
    rows.close();
  }

  // Allocation (task 3.6)

  /**
   * The heap bytes one steady-state batch may allocate per column: the views and their Arrow
   * allocation managers and reference managers, the field node, and the column's share of the
   * record batch and of Arrow's load bookkeeping. Measured at 6,560 bytes per batch of the six
   * mixed columns, about 1.1 KiB per column, for both batch sizes on JDK 25.
   */
  private static final long BATCH_BYTES_PER_COLUMN = 2 * 1024;

  /** The difference allowed between batch sizes: JIT and TLAB noise, independent of rows. */
  private static final long BATCH_BYTES_TOLERANCE = 512;

  @Test
  void aBatchAllocatesAConstantPerColumnIndependentOfItsRows() throws IOException {
    long small = heapBytesPerBatch(1_024, 64);
    long large = heapBytesPerBatch(ResultStreamReader.EXPORT_BATCH_ROWS, 12);
    String measured = "1,024 rows: " + small + " B/batch, 65,536 rows: " + large + " B/batch";
    assertTrue(Math.abs(small - large) <= BATCH_BYTES_TOLERANCE, measured);
    assertTrue(small <= BATCH_BYTES_PER_COLUMN * MIXED_TYPES.size(), measured);
    assertTrue(large <= BATCH_BYTES_PER_COLUMN * MIXED_TYPES.size(), measured);
  }

  /** The median heap bytes of {@code batches} batches of {@code rows}, after a warm-up. */
  private long heapBytesPerBatch(int rows, int batches) throws IOException {
    List<List<Object[]>> workers = new ArrayList<>();
    for (int b = 0; b < batches; b++) {
      workers.add(mixed(rows, b));
    }
    CollectedTable collected = collected(workers);
    ResultStreamReader reader = stream(collected);
    ExportedResult export = reader.export();
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long thread = Thread.currentThread().threadId();
    long[] perBatch = new long[batches];
    long exportBytes = export.governor().outstandingBytes();
    long resultBytes = rowsGovernor.outstandingBytes();
    try {
      for (int b = 0; b < batches; b++) {
        long before = threads.getThreadAllocatedBytes(thread);
        assertTrue(reader.loadNextBatch());
        perBatch[b] = threads.getThreadAllocatedBytes(thread) - before;
        assertEquals(exportBytes, export.governor().outstandingBytes(), "no export allocation");
        assertEquals(resultBytes, rowsGovernor.outstandingBytes(), "no result allocation");
      }
      assertFalse(reader.loadNextBatch());
    } finally {
      reader.close();
      export.commit();
    }
    long[] steady = java.util.Arrays.copyOfRange(perBatch, batches / 2, batches);
    java.util.Arrays.sort(steady);
    return steady[steady.length / 2];
  }

  @Test
  void validCountsAWordAtATime() {
    try (var arena = java.lang.foreign.Arena.ofConfined()) {
      var bits = arena.allocate(24);
      bits.set(java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, 0, -1L);
      bits.set(java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, 8, 0b1011L);
      assertEquals(64, ResultStreamReader.validCount(bits, 0, 64));
      assertEquals(67, ResultStreamReader.validCount(bits, 0, 70));
      assertEquals(3, ResultStreamReader.validCount(bits, 64, 6));
    }
    assertArrayEquals(new int[] {0, 1}, permutations(2)[0]);
    assertNull(ArrowExport.mapping(LogicalTypeId.DOUBLE));
  }
}
