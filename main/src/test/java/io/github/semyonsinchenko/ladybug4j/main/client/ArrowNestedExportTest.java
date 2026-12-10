package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedPublication;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.ResultHolder;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.CDataDictionaryProvider;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.DenseUnionVector;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Recursive Arrow export of internally constructed nested result columns: the child schemas, the
 * values imported through Arrow Java's C Data importer against the batches' own values, buffer
 * identity with the result storage, no export copies, rejection of incomplete schemas before any
 * retain, rollback of a batch whose export fails after its retains, and the per-schema-node heap
 * allowance of a warmed batch.
 */
class ArrowNestedExportTest {

  static final List<String> NAMES =
      List.of("id", "ints", "words", "pair", "choice", "entries", "ids");

  static final List<LogicalType> TYPES =
      List.of(
          LogicalType.INT64,
          LogicalType.list(LogicalType.INT64),
          LogicalType.array(LogicalType.STRING, 2),
          LogicalType.struct(
              List.of(
                  new StructField("a", LogicalType.BOOL),
                  new StructField("b", LogicalType.list(LogicalType.INT64)))),
          LogicalType.union(
              List.of(
                  new StructField("i", LogicalType.INT64),
                  new StructField("s", LogicalType.STRING))),
          LogicalType.map(LogicalType.STRING, LogicalType.INT64),
          LogicalType.list(LogicalType.INTERNAL_ID));

  private MemoryManager memory;
  private ResultHolder holder;
  private long exportAllocatorBaseline;

  @BeforeEach
  void openBudget() {
    memory = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(5));
    holder = holder(memory, 1L << 30);
    exportAllocatorBaseline = ArrowExport.allocator().getAllocatedMemory();
  }

  private static ResultHolder holder(MemoryManager memory, long limit) {
    return ResultHolder.create(
        MemoryGovernor.child(
            memory,
            MemoryPool.CLIENT_RESULTS,
            "nested test",
            limit,
            0,
            new MemoryMetrics(),
            SegmentLifetimeMode.RESULT_STREAM_REGION,
            null),
        "nested test");
  }

  @AfterEach
  void everythingReturned() {
    if (!holder.isClosed()) {
      holder.release();
    }
    assertTrue(holder.isClosed(), "the export released its holder token");
    assertEquals(0, memory.releaseFailures(), "no release failed");
    assertEquals(
        exportAllocatorBaseline,
        ArrowExport.allocator().getAllocatedMemory(),
        "the export allocator returned to its baseline");
    assertEquals(List.of(), memory.close(), "every holder returned its bytes");
  }

  /** The value of column {@code c} at global row {@code r}; {@code width} scales child lengths. */
  static Object value(int c, long r, int width) {
    return switch (c) {
      case 0 -> r;
      case 1 -> {
        if (r % 5 == 4) {
          yield null;
        }
        List<Object> values = new ArrayList<>();
        for (int k = 0; k < r % (width + 1); k++) {
          values.add(k == 1 && r % 3 == 0 ? null : r * 10 + k);
        }
        yield values;
      }
      case 2 -> r % 6 == 5 ? null : NestedTestValues.list("w" + r, r % 4 == 0 ? null : "x" + r);
      case 3 -> {
        if (r % 7 == 6) {
          yield null;
        }
        List<Object> items = new ArrayList<>();
        for (int k = 0; k < r % width; k++) {
          items.add(r + k);
        }
        yield NestedTestValues.struct(r % 3 == 0 ? null : r % 2 == 0, items);
      }
      case 4 ->
          r % 2 == 0
              ? NestedTestValues.union(0, r % 11 == 10 ? null : r)
              : NestedTestValues.union(1, "s" + r);
      case 5 -> {
        if (r % 9 == 8) {
          yield null;
        }
        List<Object> entries = new ArrayList<>();
        for (int k = 0; k < r % 3; k++) {
          entries.add(NestedTestValues.struct("k" + k, r + k));
        }
        yield entries;
      }
      case 6 -> {
        if (r % 8 == 7) {
          yield null;
        }
        List<Object> ids = new ArrayList<>();
        for (int k = 0; k < r % 3; k++) {
          ids.add(new InternalId(k, r));
        }
        yield ids;
      }
      default -> throw new IllegalArgumentException("column " + c);
    };
  }

  /** The columns of one batch of global rows {@code [first, first + rows)}. */
  static List<Object[]> columns(int[] which, long first, int rows, int width) {
    List<Object[]> columns = new ArrayList<>();
    for (int c : which) {
      Object[] values = new Object[rows];
      for (int i = 0; i < rows; i++) {
        values[i] = value(c, first + i, width);
      }
      columns.add(values);
    }
    return columns;
  }

  private static int[] all() {
    return new int[] {0, 1, 2, 3, 4, 5, 6};
  }

  private List<ResultBatch> batches(int[] sizes, int width) {
    List<List<Object[]>> values = new ArrayList<>();
    long first = 0;
    for (int size : sizes) {
      values.add(columns(all(), first, size, width));
      first += size;
    }
    return ResultBatches.ofTypes(NAMES, TYPES, values, holder);
  }

  private ResultStreamReader stream(
      List<String> names, List<LogicalType> types, List<ResultBatch> batches, ResultHolder into) {
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    return ArrowExport.resultStream(
        names,
        types,
        left::pollFirst,
        () -> {
          for (ResultBatch batch : left) {
            batch.close();
          }
          left.clear();
        },
        into,
        memory);
  }

  private static void export(ResultStreamReader reader, ArrowArrayStream stream) {
    Data.exportArrayStream(ArrowExport.allocator(), reader, stream);
    reader.export().commit();
  }

  /** Every row of {@code batches}, read through the batches' own views before the export. */
  static List<Object[]> values(List<ResultBatch> batches) {
    List<Object[]> rows = new ArrayList<>();
    for (ResultBatch batch : batches) {
      List<List<Object>> nested = new ArrayList<>();
      for (int c = 0; c < batch.columnCount(); c++) {
        nested.add(
            batch.columnLogicalType(c).extraTypeInfo() == LogicalType.None.NONE
                ? null
                : NestedTestValues.readAll(batch.nestedView(c)));
      }
      for (int row = 0; row < batch.rowCount(); row++) {
        Object[] values = new Object[batch.columnCount()];
        for (int c = 0; c < values.length; c++) {
          values[c] =
              nested.get(c) != null
                  ? nested.get(c).get(row)
                  : batch.isNull(row, c) ? null : batch.getLong(row, c);
        }
        rows.add(values);
      }
    }
    return rows;
  }

  /**
   * The expected value after a round trip: export publishes no union validity buffer, so a valid
   * union whose active member value is null (and a null union) both arrive as a null member value.
   */
  private static Object imported(Object value) {
    return value instanceof NestedTestValues.Union union && union.value() == null ? null : value;
  }

  /** The Java value of an imported Arrow value, in the {@link NestedTestValues} representation. */
  static Object arrow(FieldVector vector, int index) {
    if (vector instanceof DenseUnionVector union) {
      int tag = union.getTypeId(index);
      Object value = arrow((FieldVector) union.getVectorByType((byte) tag), union.getOffset(index));
      return value == null ? null : NestedTestValues.union(tag, value);
    }
    if (vector.isNull(index)) {
      return null;
    }
    return switch (vector) {
      case BigIntVector longs -> longs.get(index);
      case BitVector bits -> bits.get(index) == 1;
      case VarCharVector text -> new String(text.get(index), StandardCharsets.UTF_8);
      case ListVector list -> {
        List<Object> values = new ArrayList<>();
        for (int e = list.getElementStartIndex(index); e < list.getElementEndIndex(index); e++) {
          values.add(arrow(list.getDataVector(), e));
        }
        yield values;
      }
      case FixedSizeListVector fixed -> {
        List<Object> values = new ArrayList<>();
        for (int k = 0; k < fixed.getListSize(); k++) {
          values.add(arrow(fixed.getDataVector(), index * fixed.getListSize() + k));
        }
        yield values;
      }
      case StructVector struct -> {
        List<String> names = struct.getField().getChildren().stream().map(Field::getName).toList();
        if (names.equals(List.of("offset", "table"))
            && !struct.getField().getChildren().getFirst().isNullable()) {
          yield new InternalId(
              ((BigIntVector) struct.getChild("table")).get(index),
              ((BigIntVector) struct.getChild("offset")).get(index));
        }
        List<Object> fields = new ArrayList<>();
        for (FieldVector child : struct.getChildrenFromFields()) {
          fields.add(arrow(child, index));
        }
        yield new NestedTestValues.Struct(fields);
      }
      default -> fail("no test reading of " + vector.getClass().getSimpleName());
    };
  }

  // Schema

  @Test
  void theNestedSchemaHasTheDeclaredChildrenAndFormats() throws IOException {
    List<ResultBatch> batches = batches(new int[] {3}, 2);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        ArrowSchema schema = ArrowSchema.allocateNew(consumer)) {
      export(stream(NAMES, TYPES, batches, holder), stream);
      stream.getSchema(schema);
      try (CDataDictionaryProvider provider = new CDataDictionaryProvider()) {
        Schema imported = Data.importSchema(consumer, schema, provider);
        assertEquals(
            "id: Int(64, true), ints: List<l: Int(64, true)>,"
                + " words: FixedSizeList(2)<l: Utf8>,"
                + " pair: Struct<a: Bool, b: List<l: Int(64, true)>>,"
                + " choice: Union(Dense, [0, 1])<i: Int(64, true), s: Utf8>,"
                + " entries: Map(false)<entries: Struct<KEY: Utf8 not null, VALUE: Int(64, true)>"
                + " not null>,"
                + " ids: List<l: Struct<offset: Int(64, true) not null,"
                + " table: Int(64, true) not null>>",
            String.join(", ", imported.getFields().stream().map(Field::toString).toList()));
      }
      stream.release();
    }
  }

  @Test
  void anIncompleteOrUnmappedNestedSchemaFailsBeforeAnyBatchIsTakenOrRetained() {
    long reserved = holder.governor().outstandingBytes();
    List<LogicalType> invalid =
        List.of(
            LogicalType.union(List.of()),
            LogicalType.list(LogicalType.of(LogicalTypeId.POINTER)),
            LogicalType.struct(List.of(new StructField("n", LogicalType.NODE))),
            LogicalType.array(LogicalType.decimal(10, 2), 3));
    for (LogicalType type : invalid) {
      RuntimeException failure =
          assertThrows(
              RuntimeException.class,
              () ->
                  ArrowExport.resultStream(
                      List.of("ok", "bad"),
                      List.of(LogicalType.INT64, type),
                      () -> fail("a batch was taken before the schema check"),
                      () -> fail("the source was released by a failed schema"),
                      holder,
                      memory));
      assertTrue(
          failure instanceof IllegalArgumentException
              || failure instanceof UnsupportedFeatureException,
          failure.toString());
      if (failure instanceof UnsupportedFeatureException unsupported) {
        assertTrue(
            unsupported.diagnosticId().equals("LBJ-main-arrow-export-type")
                || unsupported.diagnosticId().equals("LBJ-common-nested-vectors"),
            unsupported.diagnosticId());
      }
    }
    // A bare nested type ID still has no mapping; prepare-time checks admit query-admitted
    // complete nested shapes.
    for (LogicalTypeId id :
        List.of(LogicalTypeId.LIST, LogicalTypeId.STRUCT, LogicalTypeId.UNION)) {
      assertEquals(null, ArrowExport.mapping(id));
    }
    for (LogicalType type :
        // Change 123, I17: nested UINT128 and DECIMAL leaves have no export.
        List.of(
            LogicalType.list(LogicalType.of(LogicalTypeId.UINT128)),
            LogicalType.list(LogicalType.list(LogicalType.decimal(38, 2))),
            LogicalType.struct(
                List.of(new LogicalType.StructField("a", LogicalType.decimal(4, 1)))),
            LogicalType.map(LogicalType.STRING, LogicalType.of(LogicalTypeId.UINT128)),
            LogicalType.union(
                List.of(
                    new LogicalType.StructField("a", LogicalType.INT64),
                    new LogicalType.StructField("b", LogicalType.of(LogicalTypeId.POINTER)))))) {
      assertThrows(
          UnsupportedFeatureException.class,
          () -> ArrowExport.requireExportable(List.of("v"), List.of(type)));
    }
    ArrowExport.requireExportable(
        List.of("l", "a", "s", "m", "u"),
        List.of(
            LogicalType.list(LogicalType.list(LogicalType.INT64)),
            LogicalType.array(LogicalType.STRING, 2),
            LogicalType.struct(List.of(new LogicalType.StructField("a", LogicalType.INT64))),
            LogicalType.map(LogicalType.STRING, LogicalType.INT64),
            LogicalType.union(List.of(new LogicalType.StructField("a", LogicalType.INT64)))));
    // Change 123: INT128 leaves export inside nested shapes, as the same 16 bytes.
    ArrowExport.requireExportable(
        List.of("l", "s"),
        List.of(
            LogicalType.list(LogicalType.of(LogicalTypeId.INT128)),
            LogicalType.struct(
                List.of(new LogicalType.StructField("a", LogicalType.of(LogicalTypeId.INT128))))));
    // Change 122: floating leaves export inside nested shapes.
    ArrowExport.requireExportable(
        List.of("d", "f", "s", "m"),
        List.of(
            LogicalType.list(LogicalType.of(LogicalTypeId.DOUBLE)),
            LogicalType.array(LogicalType.of(LogicalTypeId.FLOAT), 3),
            LogicalType.struct(
                List.of(
                    new LogicalType.StructField("a", LogicalType.of(LogicalTypeId.FLOAT)),
                    new LogicalType.StructField("b", LogicalType.of(LogicalTypeId.DOUBLE)))),
            LogicalType.map(LogicalType.STRING, LogicalType.of(LogicalTypeId.DOUBLE))));
    assertEquals(reserved, holder.governor().outstandingBytes(), "nothing was reserved");
    assertEquals(List.of("nested test"), holderNames());
  }

  private List<String> holderNames() {
    List<String> names = new ArrayList<>();
    for (MemoryStatus.HolderStatus status : memory.status().holders()) {
      names.add(status.name());
    }
    return names;
  }

  // Values, identity, copies

  @Test
  void mixedNestedBatchesImportAsTheirJavaValuesWithoutACopy() throws IOException {
    List<ResultBatch> batches = batches(new int[] {70, 2_048, 1}, 3);
    List<Object[]> expected = values(batches);
    long copiesBefore = holder.governor().metrics().snapshot().totalCopiedBytes();
    int row = 0;
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(NAMES, TYPES, batches, holder), stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = imported.getVectorSchemaRoot();
        int arrays = 0;
        while (imported.loadNextBatch()) {
          arrays++;
          for (int i = 0; i < root.getRowCount(); i++, row++) {
            for (int c = 0; c < NAMES.size(); c++) {
              assertEquals(
                  imported(expected.get(row)[c]),
                  arrow(root.getVector(c), i),
                  NAMES.get(c) + " row " + row);
            }
          }
        }
        assertEquals(3, arrays, "one array per result batch");
      }
    }
    assertEquals(expected.size(), row);
    assertEquals(0, memory.status().exportCopiedBytes(), "no nested interop copy");
    assertEquals(
        copiesBefore,
        holder.governor().metrics().snapshot().totalCopiedBytes(),
        "export adds no normalization or flattening copy");
  }

  @Test
  void everyNestedBufferIsAViewOfItsResultBatchStorage() throws IOException {
    List<String> names = NAMES.subList(1, 6);
    List<LogicalType> types = TYPES.subList(1, 6);
    List<List<Object[]>> values = new ArrayList<>();
    values.add(columns(new int[] {1, 2, 3, 4, 5}, 0, 4_000, 4));
    values.add(columns(new int[] {1, 2, 3, 4, 5}, 4_000, 9, 2));
    List<ResultBatch> batches = ResultBatches.ofTypes(names, types, values, holder);
    // Per batch, the expected address of every published buffer in schema preorder; 0 marks a
    // validity buffer that Arrow Java's loader replaces (no nulls, or all null) or an empty range.
    List<List<Long>> addresses = new ArrayList<>();
    List<long[]> owned = new ArrayList<>();
    for (ResultBatch batch : batches) {
      ResultBatch.Published published = batch.publish();
      List<Long> expected = new ArrayList<>();
      for (ResultBatch.PublishedColumn column : published.columns()) {
        assertEquals(ResultBatch.ColumnForm.NESTED, column.form());
        for (NestedPublication.Node node : column.nodes()) {
          for (int b = 0; b < node.buffers().size(); b++) {
            NestedPublication.Buffer buffer = node.buffers().get(b);
            boolean validity = b == 0 && node.layout().form() != VectorLayout.Form.DENSE_UNION;
            boolean replaced =
                validity && (node.nullCount() == 0 || node.nullCount() == node.length());
            expected.add(
                buffer.retain() == null || buffer.length() == 0 || replaced
                    ? 0L
                    : buffer.retain().addressForDiagnostics() + buffer.offset());
          }
        }
      }
      addresses.add(expected);
      for (PublicationRetain retain : published.retains()) {
        long start = retain.addressForDiagnostics();
        owned.add(new long[] {start, start + retain.buffer().capacity()});
        retain.close();
      }
    }
    int checked = 0;
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(names, types, batches, holder), stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = imported.getVectorSchemaRoot();
        int batch = 0;
        while (imported.loadNextBatch()) {
          List<ArrowBuf> actual = new ArrayList<>();
          for (FieldVector vector : root.getFieldVectors()) {
            preorder(vector, actual);
          }
          List<Long> expected = addresses.get(batch++);
          assertEquals(expected.size(), actual.size(), "one Arrow buffer per published slot");
          for (int i = 0; i < expected.size(); i++) {
            if (expected.get(i) != 0) {
              assertEquals((long) expected.get(i), actual.get(i).memoryAddress(), "buffer " + i);
              assertInside(owned, actual.get(i));
              checked++;
            }
          }
        }
        assertEquals(2, batch);
      }
    }
    assertTrue(checked > 20, "checked " + checked);
    assertEquals(0, memory.status().exportCopiedBytes());
  }

  private static void preorder(FieldVector vector, List<ArrowBuf> out) {
    out.addAll(vector.getFieldBuffers());
    for (FieldVector child : vector.getChildrenFromFields()) {
      preorder(child, out);
    }
  }

  private static void assertInside(List<long[]> owned, ArrowBuf buffer) {
    long start = buffer.memoryAddress();
    long end = start + buffer.capacity();
    for (long[] range : owned) {
      if (start >= range[0] && end <= range[1]) {
        return;
      }
    }
    fail("a nested buffer lies outside every result batch buffer");
  }

  // Failure

  @Test
  void aBatchWhoseExportFailsAfterItsRetainsClosesThemAndReportsNoCopy() throws IOException {
    List<ResultBatch> batches = batches(new int[] {10_000}, 2);
    long held = holder.governor().outstandingBytes();
    // The export's own child bitmap for the internal-ID leaves is denied by a tiny holder.
    MemoryManager tight = new MemoryManager(1L << 30, 64, Duration.ofSeconds(1));
    ResultHolder small = holder(tight, 64);
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    ResultStreamReader reader =
        ArrowExport.resultStream(NAMES, TYPES, left::pollFirst, () -> {}, small, tight);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(reader, stream);
      long liveBefore = ArrowExport.liveExportCount();
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        IOException failure = assertThrows(IOException.class, imported::loadNextBatch);
        assertTrue(
            failure.getMessage().contains("message=LBJ-processor-memory-limit"),
            failure.getMessage());
        assertEquals(liveBefore, ArrowExport.liveExportCount(), "no partial array is live");
      }
    }
    assertTrue(held > 0);
    // Change 135.20: the retains marked their slices closed; the bytes return with the region.
    assertEquals(
        0, holder.governor().resultRegion().openMemberBytes(), "every nested retain closed");
    holder.release();
    assertEquals(0, holder.governor().outstandingBytes(), "the region returned the bytes");
    assertEquals(0, tight.status().exportCopiedBytes(), "no copy reported");
    small.release();
    assertTrue(small.isClosed());
    assertEquals(List.of(), tight.close());
  }

  // Allocation

  /**
   * The heap bytes one warmed nested batch may allocate per schema node: the node's publication
   * record and buffer records, the field node, its views with their Arrow allocation and reference
   * managers, and its share of the record batch and of Arrow's load and C Data export bookkeeping.
   * Measured (JDK 25, one thread, ThreadMXBean) at 32,184 bytes per batch for the 20 nodes of the
   * {@link #TYPES} schema (about 1.6 KiB per node), equal for 1,024 and 16,384 parents and for
   * eight times longer children; the allowance leaves room for JIT and TLAB noise.
   */
  static final long BATCH_BYTES_PER_SCHEMA_NODE = 2 * 1024;

  /** The difference allowed between batch shapes: noise, independent of rows and child values. */
  static final long BATCH_BYTES_TOLERANCE = 1024;

  /** The schema nodes of {@link #TYPES}, each internal-ID leaf counted as its three fields. */
  static final int SCHEMA_NODES = 1 + 2 + 2 + 4 + 3 + 4 + 4;

  @Tag("allocation")
  @Test
  void aWarmedNestedBatchAllocatesAConstantPerSchemaNodeIndependentOfParentsAndChildren()
      throws IOException {
    long fewParents = heapBytesPerBatch(1_024, 2, 24);
    long manyParents = heapBytesPerBatch(16_384, 2, 12);
    long longChildren = heapBytesPerBatch(1_024, 16, 24);
    String measured =
        "1,024 parents: "
            + fewParents
            + " B/batch, 16,384 parents: "
            + manyParents
            + " B/batch, 1,024 parents with 8x children: "
            + longChildren
            + " B/batch, "
            + SCHEMA_NODES
            + " schema nodes";
    assertTrue(Math.abs(fewParents - manyParents) <= BATCH_BYTES_TOLERANCE, measured);
    assertTrue(Math.abs(fewParents - longChildren) <= BATCH_BYTES_TOLERANCE, measured);
    for (long bytes : new long[] {fewParents, manyParents, longChildren}) {
      assertTrue(bytes <= BATCH_BYTES_PER_SCHEMA_NODE * SCHEMA_NODES, measured);
    }
    System.out.println("nested export heap allocation: " + measured);
  }

  /** The median heap bytes of a steady-state batch, after a warm-up, and no native allocation. */
  private long heapBytesPerBatch(int rows, int width, int count) throws IOException {
    List<List<Object[]>> values = new ArrayList<>();
    for (int b = 0; b < count; b++) {
      values.add(columns(all(), (long) b * rows, rows, width));
    }
    List<ResultBatch> batches = ResultBatches.ofTypes(NAMES, TYPES, values, holder);
    ResultStreamReader reader = stream(NAMES, TYPES, batches, holder);
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long thread = Thread.currentThread().threadId();
    long[] perBatch = new long[count];
    MemoryMetrics metrics = holder.governor().metrics();
    long owners = 0;
    long arenas = 0;
    try {
      for (int b = 0; b < count; b++) {
        long before = threads.getThreadAllocatedBytes(thread);
        assertTrue(reader.loadNextBatch());
        perBatch[b] = threads.getThreadAllocatedBytes(thread) - before;
        MemoryMetrics.Snapshot snapshot = metrics.snapshot();
        if (b == 0) {
          // The first batch allocates the export's shared internal-ID child bitmap.
          owners = snapshot.ownersAllocated();
          arenas = snapshot.arenasCreated();
        } else {
          assertEquals(owners, snapshot.ownersAllocated(), "no nested native allocation");
          assertEquals(arenas, snapshot.arenasCreated(), "no arena per batch");
        }
      }
      assertFalse(reader.loadNextBatch());
    } finally {
      reader.export().abandon(true);
      reader.close();
    }
    long[] steady = java.util.Arrays.copyOfRange(perBatch, count / 2, count);
    java.util.Arrays.sort(steady);
    return steady[steady.length / 2];
  }
}
