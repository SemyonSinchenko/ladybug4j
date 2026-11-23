package io.github.semyonsinchenko.ladybug4j.main.client;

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
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.ResultHolder;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.CDataDictionaryProvider;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 113, design D6: node and relationship values export as structs of their fields in type
 * order, with the top-level field metadata {@code ladybug4j.graph_value}, borrowing the result
 * batches' buffers without a conversion copy; a field-less value fails before anything is retained.
 */
class ArrowGraphValueExportTest {

  static final LogicalType NODE =
      LogicalType.node(
          List.of(
              new StructField("_ID", LogicalType.INTERNAL_ID),
              new StructField("_LABEL", LogicalType.STRING),
              new StructField("id", LogicalType.INT64),
              new StructField("name", LogicalType.STRING),
              new StructField("score", LogicalType.of(LogicalTypeId.INT32)),
              new StructField("tags", LogicalType.list(LogicalType.STRING))));
  static final LogicalType REL =
      LogicalType.rel(
          List.of(
              new StructField("_SRC", LogicalType.INTERNAL_ID),
              new StructField("_DST", LogicalType.INTERNAL_ID),
              new StructField("_LABEL", LogicalType.STRING),
              new StructField("_ID", LogicalType.INTERNAL_ID),
              new StructField("since", LogicalType.DATE),
              new StructField("w", LogicalType.INT64)));
  static final List<String> NAMES = List.of("a", "r");
  static final List<LogicalType> TYPES = List.of(NODE, REL);

  private MemoryManager memory;
  private ResultHolder holder;
  private long exportAllocatorBaseline;

  @BeforeEach
  void openBudget() {
    memory = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(5));
    holder =
        ResultHolder.create(
            MemoryGovernor.child(
                memory,
                MemoryPool.CLIENT_RESULTS,
                "graph test",
                1L << 30,
                0,
                new MemoryMetrics(),
                SegmentLifetimeMode.RESULT_STREAM_REGION,
                null),
            "graph test");
    exportAllocatorBaseline = ArrowExport.allocator().getAllocatedMemory();
  }

  @AfterEach
  void everythingReturned() {
    if (!holder.isClosed()) {
      holder.release();
    }
    assertEquals(0, memory.releaseFailures(), "no release failed");
    assertEquals(
        exportAllocatorBaseline,
        ArrowExport.allocator().getAllocatedMemory(),
        "the export allocator returned to its baseline");
    assertEquals(List.of(), memory.close(), "every holder returned its bytes");
  }

  /** Row {@code r}: two labels, missing and null properties, and a null relationship weight. */
  static Object[] row(long r) {
    boolean p = r % 3 != 2;
    Object node =
        NestedTestValues.struct(
            new InternalId(p ? 0 : 1, r),
            p ? "P" : "Q",
            r,
            r % 4 == 1 ? null : "n" + r,
            p && r % 5 != 0 ? (int) (r % 11) : null,
            p ? NestedTestValues.list("t" + r, r % 2 == 0 ? null : "u") : null);
    Object rel =
        NestedTestValues.struct(
            new InternalId(0, r),
            new InternalId(p ? 0 : 1, r + 1),
            r % 2 == 0 ? "KNOWS" : "LIKES",
            new InternalId(r % 2 == 0 ? 2 : 4, r),
            (int) r,
            r % 6 == 3 ? null : r * 10);
    return new Object[] {node, rel};
  }

  private List<ResultBatch> batches(int... sizes) {
    List<List<Object[]>> values = new ArrayList<>();
    long first = 0;
    for (int size : sizes) {
      Object[] nodes = new Object[size];
      Object[] rels = new Object[size];
      for (int i = 0; i < size; i++) {
        Object[] row = row(first + i);
        nodes[i] = row[0];
        rels[i] = row[1];
      }
      values.add(List.of(nodes, rels));
      first += size;
    }
    return ResultBatches.ofTypes(NAMES, TYPES, values, holder);
  }

  private ResultStreamReader stream(List<ResultBatch> batches) {
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    return ArrowExport.resultStream(
        NAMES,
        TYPES,
        left::pollFirst,
        () -> {
          for (ResultBatch batch : left) {
            batch.close();
          }
          left.clear();
        },
        holder,
        memory);
  }

  private static void export(ResultStreamReader reader, ArrowArrayStream stream) {
    Data.exportArrayStream(ArrowExport.allocator(), reader, stream);
    reader.export().commit();
  }

  @Test
  void nodeAndRelationshipSchemaCarriesFieldsAndTheGraphValueMetadata() throws IOException {
    List<ResultBatch> batches = batches(3);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        ArrowSchema schema = ArrowSchema.allocateNew(consumer)) {
      export(stream(batches), stream);
      stream.getSchema(schema);
      try (CDataDictionaryProvider provider = new CDataDictionaryProvider()) {
        Schema imported = Data.importSchema(consumer, schema, provider);
        String id = "Struct<offset: Int(64, true) not null, table: Int(64, true) not null>";
        assertEquals(
            "a: Struct<_ID: "
                + id
                + ", _LABEL: Utf8, id: Int(64, true), name: Utf8, score: Int(32, true),"
                + " tags: List<l: Utf8>>",
            imported.getFields().get(0).toString());
        assertEquals(
            "r: Struct<_SRC: "
                + id
                + ", _DST: "
                + id
                + ", _LABEL: Utf8, _ID: "
                + id
                + ", since: Date(DAY), w: Int(64, true)>",
            imported.getFields().get(1).toString());
        assertEquals(
            Map.of(ArrowExport.GRAPH_VALUE_METADATA, "node"),
            imported.getFields().get(0).getMetadata());
        assertEquals(
            Map.of(ArrowExport.GRAPH_VALUE_METADATA, "rel"),
            imported.getFields().get(1).getMetadata());
        for (Field field : imported.getFields()) {
          for (Field child : field.getChildren()) {
            assertTrue(child.getMetadata().isEmpty(), "only the top-level field is marked");
          }
        }
      }
      stream.release();
    }
  }

  @Test
  void valuesRoundTripWithoutAConversionCopy() throws IOException {
    List<ResultBatch> batches = batches(70, 2_048, 1);
    List<Object[]> expected = ArrowNestedExportTest.values(batches);
    long copiesBefore = holder.governor().metrics().snapshot().totalCopiedBytes();
    int row = 0;
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(batches), stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = imported.getVectorSchemaRoot();
        while (imported.loadNextBatch()) {
          for (int i = 0; i < root.getRowCount(); i++, row++) {
            for (int c = 0; c < NAMES.size(); c++) {
              assertEquals(
                  expected.get(row)[c], arrow(root.getVector(c), i), NAMES.get(c) + " row " + row);
              assertEquals(row(row)[c], expected.get(row)[c], "Java batch value of row " + row);
            }
          }
        }
      }
    }
    assertEquals(expected.size(), row);
    assertEquals(0, memory.status().exportCopiedBytes(), "no nested conversion copy");
    assertEquals(
        copiesBefore,
        holder.governor().metrics().snapshot().totalCopiedBytes(),
        "export adds no normalization or flattening copy");
  }

  /**
   * Change 135.20: the last release marked every slice closed; the bytes return once, when the
   * result's stream region closes with the test's own holder token.
   */
  private void assertReturnedWithTheRegion(String what) {
    assertEquals(0, holder.governor().resultRegion().openMemberBytes(), what);
    holder.release();
    assertEquals(0, clientResultBytes(), what);
  }

  private long clientResultBytes() {
    return memory.status().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
  }

  /** Every array of an exported three-batch value stream, unimported. */
  private static List<ArrowArray> arrays(BufferAllocator consumer, ArrowArrayStream stream)
      throws IOException {
    List<ArrowArray> arrays = new ArrayList<>();
    while (true) {
      ArrowArray array = ArrowArray.allocateNew(consumer);
      stream.getNext(array);
      if (array.snapshot().release == 0) {
        array.close();
        return arrays;
      }
      arrays.add(array);
    }
  }

  private static void release(AutoCloseable structure) {
    switch (structure) {
      case ArrowArray array -> {
        array.release();
        array.close();
      }
      case ArrowArrayStream stream -> {
        stream.release();
        stream.close();
      }
      default -> throw new IllegalStateException(String.valueOf(structure));
    }
  }

  /**
   * Node and relationship arrays follow the bridge release rules ({@link ArrowNestedBridgeTest}):
   * the result bytes stay held until the last of the stream and its arrays is released, in
   * stream-first and reverse order, and the bytes return exactly once.
   */
  @Test
  @Timeout(60)
  void streamFirstAndReverseValueArrayReleasesReturnEveryByteOnce() throws IOException {
    for (boolean streamFirst : new boolean[] {true, false}) {
      if (!streamFirst) {
        // Each export takes its holder; the next one starts on a fresh budget.
        everythingReturned();
        openBudget();
      }
      try (BufferAllocator consumer = new RootAllocator()) {
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        export(stream(batches(70, 2_048, 1)), stream);
        List<ArrowArray> arrays = arrays(consumer, stream);
        assertEquals(3, arrays.size());
        assertTrue(clientResultBytes() > 0, "the live value arrays hold their bytes");
        if (streamFirst) {
          release(stream);
        }
        Collections.reverse(arrays);
        for (ArrowArray array : arrays) {
          assertTrue(clientResultBytes() > 0, "held until the final release");
          release(array);
        }
        if (!streamFirst) {
          assertTrue(clientResultBytes() > 0, "the stream holds its export");
          release(stream);
        }
        assertReturnedWithTheRegion("streamFirst " + streamFirst);
      }
    }
  }

  /** The stream and its value arrays released together from foreign threads in random order. */
  @Test
  @Timeout(60)
  void foreignThreadsReleaseValueArraysInRandomOrder() throws Exception {
    SplittableRandom random = new SplittableRandom(0x113_0606L);
    for (int iteration = 0; iteration < 4; iteration++) {
      if (iteration > 0) {
        everythingReturned();
        openBudget();
      }
      try (BufferAllocator consumer = new RootAllocator()) {
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        export(stream(batches(70, 2_048, 1)), stream);
        List<AutoCloseable> owners = new ArrayList<>(arrays(consumer, stream));
        owners.add(stream);
        for (int i = owners.size() - 1; i > 0; i--) {
          Collections.swap(owners, i, random.nextInt(i + 1));
        }
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        for (AutoCloseable owner : owners) {
          Thread thread =
              new Thread(
                  () -> {
                    try {
                      assertTrue(go.await(10, TimeUnit.SECONDS));
                      release(owner);
                    } catch (Throwable thrown) {
                      failure.compareAndSet(null, thrown);
                    }
                  });
          thread.start();
          threads.add(thread);
        }
        go.countDown();
        for (Thread thread : threads) {
          thread.join(TimeUnit.SECONDS.toMillis(10));
          assertFalse(thread.isAlive(), "a release thread did not end");
        }
        assertNull(failure.get());
        assertReturnedWithTheRegion("iteration " + iteration);
      }
    }
  }

  /** {@link ArrowNestedExportTest#arrow} with INT32 and DATE leaves. */
  private static Object arrow(FieldVector vector, int index) {
    if (vector instanceof IntVector ints) {
      return ints.isNull(index) ? null : ints.get(index);
    }
    if (vector instanceof org.apache.arrow.vector.DateDayVector days) {
      return days.isNull(index) ? null : days.get(index);
    }
    // A graph list's elements, and a path's lists, read their struct leaves through this method.
    if (vector instanceof org.apache.arrow.vector.complex.ListVector list
        && list.getDataVector() instanceof org.apache.arrow.vector.complex.StructVector) {
      if (list.isNull(index)) {
        return null;
      }
      List<Object> elements = new ArrayList<>();
      FieldVector data = (FieldVector) list.getDataVector();
      for (int e = list.getElementStartIndex(index); e < list.getElementEndIndex(index); e++) {
        elements.add(arrow(data, e));
      }
      return elements;
    }
    if (vector instanceof org.apache.arrow.vector.complex.StructVector struct
        && !struct.isNull(index)
        && !struct.getField().getChildren().getFirst().getName().equals("offset")) {
      List<Object> fields = new ArrayList<>();
      for (FieldVector child : struct.getChildrenFromFields()) {
        fields.add(arrow(child, index));
      }
      return new NestedTestValues.Struct(fields);
    }
    return ArrowNestedExportTest.arrow(vector, index);
  }

  /**
   * Every imported data buffer, the internal-ID children's included, lies inside a result batch
   * buffer. Validity buffers are skipped: Arrow Java's loader replaces some of them. Internal-ID
   * children are synthesized nodes over the published buffers, so slots do not pair one to one.
   */
  @Test
  void everyValueDataBufferIsAViewOfItsResultBatchStorage() throws IOException {
    List<ResultBatch> batches = batches(4_000, 9);
    List<long[]> owned = new ArrayList<>();
    for (ResultBatch batch : batches) {
      for (PublicationRetain retain : batch.publish().retains()) {
        long start = retain.addressForDiagnostics();
        owned.add(new long[] {start, start + retain.buffer().capacity()});
        retain.close();
      }
    }
    int checked = 0;
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(batches), stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = imported.getVectorSchemaRoot();
        int batch = 0;
        while (imported.loadNextBatch()) {
          batch++;
          List<ArrowBuf> data = new ArrayList<>();
          for (FieldVector vector : root.getFieldVectors()) {
            dataBuffers(vector, data);
          }
          for (ArrowBuf buffer : data) {
            if (buffer.capacity() > 0) {
              assertInside(owned, buffer);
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

  /** The non-validity buffers of {@code vector} and its descendants, in preorder. */
  private static void dataBuffers(FieldVector vector, List<ArrowBuf> out) {
    List<ArrowBuf> buffers = vector.getFieldBuffers();
    for (int b = 1; b < buffers.size(); b++) {
      out.add(buffers.get(b));
    }
    for (FieldVector child : vector.getChildrenFromFields()) {
      dataBuffers(child, out);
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
    fail("a value buffer lies outside every result batch buffer");
  }

  // ---------------------------------------------------------------------------------------------
  // Change 114, design D7: path values and graph lists.

  static final LogicalType PATH = LogicalType.recursiveRel(NODE, REL);
  static final List<String> PATH_NAMES = List.of("p", "ns");
  static final List<LogicalType> PATH_TYPES = List.of(PATH, LogicalType.list(NODE));

  /**
   * Row {@code r}: a path of length {@code r % 4} over two relationship groups, with null
   * properties, and its node list.
   */
  static Object[] pathRow(long r) {
    int length = (int) (r % 4);
    List<Object> nodes = new ArrayList<>();
    List<Object> rels = new ArrayList<>();
    for (int k = 0; k <= length; k++) {
      nodes.add(row(r * 5 + k)[0]);
      if (k < length) {
        rels.add(row(r * 5 + k)[1]);
      }
    }
    return new Object[] {NestedTestValues.struct(nodes, rels), nodes};
  }

  private List<ResultBatch> pathBatches(int... sizes) {
    List<List<Object[]>> values = new ArrayList<>();
    long first = 0;
    for (int size : sizes) {
      Object[] paths = new Object[size];
      Object[] lists = new Object[size];
      for (int i = 0; i < size; i++) {
        Object[] row = pathRow(first + i);
        paths[i] = row[0];
        lists[i] = row[1];
      }
      values.add(List.of(paths, lists));
      first += size;
    }
    return ResultBatches.ofTypes(PATH_NAMES, PATH_TYPES, values, holder);
  }

  private ResultStreamReader pathStream(List<ResultBatch> batches) {
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    return ArrowExport.resultStream(
        PATH_NAMES,
        PATH_TYPES,
        left::pollFirst,
        () -> {
          for (ResultBatch batch : left) {
            batch.close();
          }
          left.clear();
        },
        holder,
        memory);
  }

  @Test
  void pathSchemaMarksThePathAndEveryGraphListElement() throws IOException {
    List<ResultBatch> batches = pathBatches(3);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        ArrowSchema schema = ArrowSchema.allocateNew(consumer)) {
      export(pathStream(batches), stream);
      stream.getSchema(schema);
      try (CDataDictionaryProvider provider = new CDataDictionaryProvider()) {
        Schema imported = Data.importSchema(consumer, schema, provider);
        Field path = imported.getFields().get(0);
        assertEquals(Map.of(ArrowExport.GRAPH_VALUE_METADATA, "path"), path.getMetadata());
        assertEquals(
            List.of("_NODES", "_RELS"), path.getChildren().stream().map(Field::getName).toList());
        Field nodeElement = path.getChildren().get(0).getChildren().getFirst();
        Field relElement = path.getChildren().get(1).getChildren().getFirst();
        assertEquals("l", nodeElement.getName());
        assertEquals(Map.of(ArrowExport.GRAPH_VALUE_METADATA, "node"), nodeElement.getMetadata());
        assertEquals(Map.of(ArrowExport.GRAPH_VALUE_METADATA, "rel"), relElement.getMetadata());
        assertTrue(
            path.getChildren().get(0).getMetadata().isEmpty(), "the list itself is unmarked");
        Field list = imported.getFields().get(1);
        assertTrue(list.getMetadata().isEmpty(), "a graph list marks its element field");
        assertEquals(
            Map.of(ArrowExport.GRAPH_VALUE_METADATA, "node"),
            list.getChildren().getFirst().getMetadata());
      }
      stream.release();
    }
  }

  @Test
  void pathsRoundTripOverTheResultBuffersWithoutAConversionCopy() throws IOException {
    List<ResultBatch> batches = pathBatches(70, 2_048, 1);
    List<Object[]> expected = ArrowNestedExportTest.values(batches);
    List<long[]> owned = new ArrayList<>();
    for (ResultBatch batch : batches) {
      for (PublicationRetain retain : batch.publish().retains()) {
        long start = retain.addressForDiagnostics();
        owned.add(new long[] {start, start + retain.buffer().capacity()});
        retain.close();
      }
    }
    long copiesBefore = holder.governor().metrics().snapshot().totalCopiedBytes();
    int row = 0;
    int checked = 0;
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(pathStream(batches), stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = imported.getVectorSchemaRoot();
        while (imported.loadNextBatch()) {
          for (int i = 0; i < root.getRowCount(); i++, row++) {
            for (int c = 0; c < PATH_NAMES.size(); c++) {
              assertEquals(
                  expected.get(row)[c],
                  arrow(root.getVector(c), i),
                  PATH_NAMES.get(c) + " row " + row);
              assertEquals(pathRow(row)[c], expected.get(row)[c], "Java batch value of row " + row);
            }
          }
          List<ArrowBuf> data = new ArrayList<>();
          for (FieldVector vector : root.getFieldVectors()) {
            dataBuffers(vector, data);
          }
          for (ArrowBuf buffer : data) {
            if (buffer.capacity() > 0) {
              assertInside(owned, buffer);
              checked++;
            }
          }
        }
      }
    }
    assertEquals(expected.size(), row);
    assertTrue(checked > 20, "checked " + checked);
    assertEquals(0, memory.status().exportCopiedBytes(), "no nested conversion copy");
    assertEquals(
        copiesBefore,
        holder.governor().metrics().snapshot().totalCopiedBytes(),
        "export adds no normalization or flattening copy");
  }

  @Test
  void aFieldLessOrNestedValueFailsBeforeAnyBatchIsTakenOrRetained() {
    long reserved = holder.governor().outstandingBytes();
    for (LogicalType type :
        List.of(
            LogicalType.NODE,
            LogicalType.REL,
            LogicalType.list(LogicalType.list(NODE)),
            LogicalType.withExtraTypeInfo(
                io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId
                    .RECURSIVE_REL,
                new LogicalType.StructTypeInfo(List.of())),
            LogicalType.struct(List.of(new StructField("n", REL))))) {
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () ->
                  ArrowExport.resultStream(
                      List.of("ok", "bad"),
                      List.of(LogicalType.INT64, type),
                      () -> fail("a batch was taken before the schema check"),
                      () -> fail("the source was released by a failed schema"),
                      holder,
                      memory),
              type.toString());
      assertTrue(
          failure.diagnosticId().equals("LBJ-main-arrow-export-type")
              || failure.diagnosticId().equals("LBJ-common-nested-vectors"),
          failure.diagnosticId());
      assertThrows(
          UnsupportedFeatureException.class,
          () -> ArrowExport.requireExportable(List.of("v"), List.of(type)),
          type.toString());
    }
    ArrowExport.requireExportable(NAMES, TYPES);
    assertEquals(reserved, holder.governor().outstandingBytes(), "nothing was reserved");
  }

  /**
   * The schema nodes of {@link #TYPES}: node 1 + _ID 3 + 4 properties, one with a list child, and
   * relationship 1 + three IDs of 3 + 3 other fields.
   */
  static final int SCHEMA_NODES = (1 + 3 + 1 + 1 + 1 + 1 + 2) + (1 + 3 * 3 + 1 + 1 + 1);

  /**
   * A warmed value batch's export allocates a constant per schema node, the same for 1,024 and
   * 16,384 rows, and no native memory after the first batch, as nested exports do.
   */
  @Tag("allocation")
  @Test
  void aWarmedValueBatchAllocatesAConstantPerSchemaNodeIndependentOfRows() throws IOException {
    long few = heapBytesPerBatch(1_024, 24);
    long many = heapBytesPerBatch(16_384, 12);
    String measured = "1,024 rows: " + few + " B/batch, 16,384 rows: " + many + " B/batch";
    assertTrue(Math.abs(few - many) <= ArrowNestedExportTest.BATCH_BYTES_TOLERANCE, measured);
    for (long bytes : new long[] {few, many}) {
      assertTrue(
          bytes <= ArrowNestedExportTest.BATCH_BYTES_PER_SCHEMA_NODE * SCHEMA_NODES, measured);
    }
  }

  private long heapBytesPerBatch(int rows, int count) throws IOException {
    int[] sizes = new int[count];
    java.util.Arrays.fill(sizes, rows);
    return heapBytesPerBatch(stream(batches(sizes)), count);
  }

  /** The path schema nodes: path, two lists and their elements, then the node list. */
  static final int PATH_SCHEMA_NODES =
      (1 + 1 + (1 + 3 + 1 + 1 + 1 + 1 + 2) + 1 + (1 + 3 * 3 + 1 + 1 + 1))
          + (1 + (1 + 3 + 1 + 1 + 1 + 1 + 2));

  /** As for node and relationship values, a warmed path batch allocates a constant per node. */
  @Tag("allocation")
  @Test
  void aWarmedPathBatchAllocatesAConstantPerSchemaNodeIndependentOfRows() throws IOException {
    int[] few = new int[24];
    java.util.Arrays.fill(few, 1_024);
    int[] many = new int[12];
    java.util.Arrays.fill(many, 16_384);
    long fewBytes = heapBytesPerBatch(pathStream(pathBatches(few)), few.length);
    long manyBytes = heapBytesPerBatch(pathStream(pathBatches(many)), many.length);
    String measured =
        "1,024 rows: " + fewBytes + " B/batch, 16,384 rows: " + manyBytes + " B/batch";
    assertTrue(
        Math.abs(fewBytes - manyBytes) <= ArrowNestedExportTest.BATCH_BYTES_TOLERANCE, measured);
    for (long bytes : new long[] {fewBytes, manyBytes}) {
      assertTrue(
          bytes <= ArrowNestedExportTest.BATCH_BYTES_PER_SCHEMA_NODE * PATH_SCHEMA_NODES, measured);
    }
  }

  private long heapBytesPerBatch(ResultStreamReader reader, int count) throws IOException {
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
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
          owners = snapshot.ownersAllocated();
          arenas = snapshot.arenasCreated();
        } else {
          assertEquals(owners, snapshot.ownersAllocated(), "no native allocation per batch");
          assertEquals(arenas, snapshot.arenasCreated(), "no arena per batch");
        }
      }
      assertTrue(!reader.loadNextBatch());
    } finally {
      reader.export().abandon(true);
      reader.close();
    }
    long[] steady = java.util.Arrays.copyOfRange(perBatch, count / 2, count);
    java.util.Arrays.sort(steady);
    return steady[steady.length / 2];
  }
}
