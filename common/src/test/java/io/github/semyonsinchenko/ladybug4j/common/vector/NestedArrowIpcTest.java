package io.github.semyonsinchenko.ladybug4j.common.vector;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.struct;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.union;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.ArrowForeignViews;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.BufferLayout.BufferType;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.IntervalMonthDayNanoVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.TypeLayout;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.VectorUnloader;
import org.apache.arrow.vector.complex.DenseUnionVector;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.ipc.ArrowStreamWriter;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.apache.arrow.vector.ipc.message.ArrowRecordBatch;
import org.apache.arrow.vector.types.IntervalUnit;
import org.apache.arrow.vector.types.UnionMode;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Nested Arrow IPC readiness: list-of-struct, fixed-list-of-list, and dense-union batches with
 * empty and null children are adapted through {@link NestedPublication} and {@link
 * NestedArrowVectors} without copying, written with Arrow Java's IPC stream writer, and read back
 * with its reader; schema, field nodes, buffer kinds and bytes, and values agree. No native binary
 * and no object serializer is involved. Every test closes back to the governor's and both Arrow
 * allocators' baselines.
 */
@Timeout(60)
class NestedArrowIpcTest {

  private static final LogicalType INT16 = LogicalType.of(LogicalTypeId.INT16);
  private static final LogicalType INT32 = LogicalType.of(LogicalTypeId.INT32);

  private static final LogicalType LIST_OF_STRUCT =
      LogicalType.list(
          LogicalType.struct(
              List.of(
                  new StructField("a", LogicalType.INT64),
                  new StructField("b", LogicalType.STRING),
                  new StructField("c", LogicalType.BOOL))));
  private static final LogicalType FIXED_LIST_OF_LIST =
      LogicalType.array(LogicalType.list(INT32), 2);
  private static final LogicalType UNION =
      LogicalType.union(
          List.of(
              new StructField("i", LogicalType.INT64),
              new StructField("s", LogicalType.STRING),
              new StructField("l", LogicalType.list(INT16))));

  private static final List<Object> LIST_OF_STRUCT_VALUES =
      list(
          list(struct(1L, "x", true), null, struct(null, "yz", false)),
          list(),
          null,
          list(struct(4L, null, null)),
          list(),
          list(struct(6L, "", true)));
  private static final List<Object> FIXED_LIST_OF_LIST_VALUES =
      list(
          list(list(1, 2), list()),
          null,
          list(null, list((Object) null)),
          list(list(), list(3)),
          list(list(5), list(6, 7)),
          list(list(), list()));
  private static final List<Object> UNION_VALUES =
      list(
          union(0, 5L),
          union(1, "hi"),
          union(2, list()),
          union(1, null),
          union(2, list((short) 7, null)),
          null);

  /**
   * Export publishes no union validity buffer, so a valid union with a null active member value and
   * a null union both read back as a null member value: native loses the parent bit the same way.
   */
  private static final List<Object> UNION_EXPECTED =
      list(
          union(0, 5L),
          union(1, "hi"),
          union(2, list()),
          null,
          union(2, list((short) 7, null)),
          null);

  private static final List<String> NAMES = List.of("ls", "fl", "u");

  private MemoryMetrics metrics;
  private MemoryGovernor governor;
  private MemoryScope scope;
  private BufferAllocator writerAllocator;
  private BufferAllocator readerAllocator;

  @BeforeEach
  void open() {
    metrics = new MemoryMetrics();
    governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    scope = MemoryScope.create("nested-ipc", ScopeRole.WORKER);
    writerAllocator = new RootAllocator();
    readerAllocator = new RootAllocator();
  }

  @AfterEach
  void closeAll() {
    assertEquals(0, writerAllocator.getAllocatedMemory(), "every adapter view and buffer released");
    assertEquals(0, readerAllocator.getAllocatedMemory(), "every IPC-read buffer released");
    writerAllocator.close();
    readerAllocator.close();
    scope.close();
    assertEquals(0, metrics.snapshot().currentBytes(), "every byte returns to the governor");
  }

  @Test
  void mixedNestedBatchRoundTripsThroughArrowIpc() throws IOException {
    try (DataChunk chunk = mixedChunk(scope)) {
      List<NestedPublication> publications = retainAll(chunk);
      List<long[]> expectedNodes = new ArrayList<>();
      List<List<List<byte[]>>> expectedBytes = new ArrayList<>();
      for (NestedPublication publication : publications) {
        expectedBytes.add(capture(publication, expectedNodes));
      }
      List<List<VectorLayout>> layouts = new ArrayList<>();
      for (NestedPublication publication : publications) {
        List<VectorLayout> column = new ArrayList<>();
        for (NestedPublication.Node node : publication.nodes()) {
          column.add(node.layout());
        }
        layouts.add(column);
      }

      byte[] stream;
      try (NestedArrowVectors adapted = adaptAll(publications)) {
        VectorSchemaRoot root = adapted.root();
        assertEquals(expectedSchema(), root.getSchema());
        assertEquals(6, root.getRowCount());
        assertColumnValues(root);
        stream = write(root);
      }

      try (ArrowStreamReader reader =
          new ArrowStreamReader(new ByteArrayInputStream(stream), readerAllocator)) {
        assertTrue(reader.loadNextBatch());
        VectorSchemaRoot read = reader.getVectorSchemaRoot();
        assertEquals(expectedSchema(), read.getSchema());
        assertEquals(6, read.getRowCount());
        assertColumnValues(read);

        try (ArrowRecordBatch batch = new VectorUnloader(read).getRecordBatch()) {
          List<ArrowFieldNode> nodes = batch.getNodes();
          assertEquals(expectedNodes.size(), nodes.size(), "one field node per published node");
          for (int i = 0; i < nodes.size(); i++) {
            assertEquals(expectedNodes.get(i)[0], nodes.get(i).getLength(), "node " + i);
            assertEquals(expectedNodes.get(i)[1], nodes.get(i).getNullCount(), "node " + i);
          }
        }
        for (int c = 0; c < NAMES.size(); c++) {
          List<FieldVector> preorder = new ArrayList<>();
          preorder(read.getVector(c), preorder);
          assertEquals(layouts.get(c).size(), preorder.size());
          for (int n = 0; n < preorder.size(); n++) {
            assertPhysicalForm(layouts.get(c).get(n), preorder.get(n), expectedBytes.get(c).get(n));
          }
        }
        assertFalse(reader.loadNextBatch());
      }
    }
  }

  @Test
  void adaptationIsZeroCopyBeforeIpcIo() throws IOException {
    try (DataChunk chunk = mixedChunk(scope)) {
      List<NestedPublication> publications = retainAll(chunk);
      List<List<NestedPublication.Node>> nodes = new ArrayList<>();
      for (NestedPublication publication : publications) {
        nodes.add(publication.nodes());
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      try (NestedArrowVectors adapted = adaptAll(publications)) {
        MemoryMetrics.Snapshot after = metrics.snapshot();
        assertEquals(before.totalCopiedBytes(), after.totalCopiedBytes(), "adaptation copies none");
        assertEquals(before.interopCopyBytes(), after.interopCopyBytes());
        assertEquals(before.currentBytes(), after.currentBytes(), "no governed allocation");
        assertEquals(before.arrowWrappers() + 3, after.arrowWrappers(), "one wrapper per column");
        assertTrue(adapted.viewsCreated() > 0);

        int checkedViews = 0;
        int sharedViews = 0;
        for (int c = 0; c < NAMES.size(); c++) {
          List<ValueVector> sources = new ArrayList<>();
          preorder(chunk.vector(c), sources);
          List<FieldVector> wrappers = new ArrayList<>();
          preorder(adapted.root().getVector(c), wrappers);
          assertEquals(sources.size(), wrappers.size());
          for (int n = 0; n < sources.size(); n++) {
            NestedPublication.Node node = nodes.get(c).get(n);
            List<ArrowBuf> arrowBuffers = wrappers.get(n).getFieldBuffers();
            for (int s = 0; s < node.buffers().size(); s++) {
              NestedPublication.Buffer buffer = node.buffers().get(s);
              if (buffer.retain() == null || buffer.length() == 0) {
                continue;
              }
              // The view is exactly the vector's buffer, by address.
              assertEquals(
                  sourceAddress(sources.get(n), s),
                  adapted.viewAddressForDiagnostics(c, n, s),
                  "column " + c + " node " + n + " slot " + s);
              boolean shares = adapted.sharesView(c, n, s, arrowBuffers.get(s));
              boolean derivableValidity =
                  isValiditySlot(node.layout(), s)
                      && (node.nullCount() == 0 || node.nullCount() == node.length());
              // Arrow loaded the view itself (shared reference count). Only an all-valid or
              // all-null validity bitmap may instead be derived by Arrow from the node counts.
              assertTrue(shares || derivableValidity, "column " + c + " node " + n + " slot " + s);
              if (!isValiditySlot(node.layout(), s) || !derivableValidity) {
                sharedViews++;
              }
              checkedViews++;
            }
          }
        }
        assertEquals(adapted.viewsCreated(), checkedViews);
        assertTrue(sharedViews > 0);

        // Writes to the vector are visible through the wrapper: same bytes, not a snapshot.
        ValueVector fieldA = chunk.vector(0).child(0).child(0);
        fieldA.setLong(0, 42);
        ListVector listOfStruct = (ListVector) adapted.root().getVector(0);
        StructVector entries = (StructVector) listOfStruct.getDataVector();
        assertEquals(42L, ((BigIntVector) entries.getChild("a")).get(0));

        write(adapted.root());
        assertEquals(before.totalCopiedBytes(), metrics.snapshot().totalCopiedBytes());
      }
    }
  }

  @Test
  void everyViewAndRetainReleasesExactlyOnceAndOutlivesTheSourceBatch() throws IOException {
    MemoryScope batchScope = MemoryScope.create("nested-ipc-batch", ScopeRole.WORKER);
    NestedArrowVectors adapted;
    try (DataChunk chunk = mixedChunk(batchScope)) {
      adapted = adaptAll(retainAll(chunk));
    } finally {
      batchScope.close();
    }
    // The retains keep the closed batch's owners alive and accounted until the adapter closes.
    assertTrue(metrics.snapshot().currentBytes() > 0);
    int created = adapted.viewsCreated();
    assertEquals(0, adapted.viewsReleased(), "the wrappers hold every view");
    byte[] stream = write(adapted.root());
    assertEquals(0, adapted.viewsReleased(), "IPC writing releases only its own references");

    adapted.close();
    assertEquals(created, adapted.viewsCreated());
    assertEquals(created, adapted.viewsReleased(), "each view released exactly once");
    assertEquals(0, metrics.snapshot().currentBytes(), "every retain closed");
    assertEquals(0, writerAllocator.getAllocatedMemory());
    adapted.close();
    assertEquals(created, adapted.viewsReleased(), "close is idempotent");
    assertThrows(IllegalStateException.class, adapted::root);

    try (ArrowStreamReader reader =
        new ArrowStreamReader(new ByteArrayInputStream(stream), readerAllocator)) {
      assertTrue(reader.loadNextBatch());
      assertColumnValues(reader.getVectorSchemaRoot());
    }
  }

  @Test
  void anIntervalLeafIsAMonthDayNanoFieldOverItsPublishedBytes() {
    try (DataChunk chunk = DataChunk.create(2, governor, scope)) {
      ValueVector intervals =
          ValueVector.allocate(
              VectorLayout.forPhysicalType(PhysicalTypeId.INTERVAL),
              2,
              chunk.state(),
              governor,
              scope);
      chunk.setVector(0, intervals);
      intervals.setBaseAndCount(0, 2);
      intervals.setInt128(0, IntervalMath.word0(1, -2), 3_000);
      intervals.setNull(1);
      long copiedBefore = metrics.snapshot().totalCopiedBytes();
      try (NestedPublication publication = NestedPublication.retain(intervals);
          NestedArrowVectors adapted =
              NestedArrowVectors.adapt(
                  List.of("i"),
                  List.of(LogicalType.of(LogicalTypeId.INTERVAL)),
                  List.of(publication),
                  writerAllocator,
                  metrics)) {
        FieldVector column = adapted.root().getVector(0);
        assertEquals(
            new ArrowType.Interval(IntervalUnit.MONTH_DAY_NANO), column.getField().getType());
        IntervalMonthDayNanoVector typed =
            assertInstanceOf(IntervalMonthDayNanoVector.class, column);
        assertEquals(1, typed.getObject(0).getPeriod().getMonths());
        assertEquals(-2, typed.getObject(0).getPeriod().getDays());
        assertEquals(3_000, typed.getObject(0).getDuration().toNanos());
        assertTrue(typed.isNull(1));
        assertEquals(copiedBefore, metrics.snapshot().totalCopiedBytes());
      }
    }
  }

  @Test
  void mismatchedTypesAndRowsFailBeforeAnyView() {
    try (DataChunk chunk = DataChunk.create(3, governor, scope)) {
      ValueVector wide =
          ValueVector.allocate(
              VectorLayout.fixedWidth(16, true), 3, chunk.state(), governor, scope);
      chunk.setVector(0, wide);
      wide.setBaseAndCount(0, 2);
      ValueVector lists =
          NestedTestValues.vector(
              LIST_OF_STRUCT, list(list(), null, list()), chunk.state(), governor, scope);
      chunk.setVector(1, lists);
      try (NestedPublication good = NestedPublication.retain(lists);
          NestedPublication bad = NestedPublication.retain(wide)) {
        // A complete type whose layout differs from the published one.
        assertThrows(
            IllegalArgumentException.class,
            () ->
                NestedArrowVectors.adapt(
                    List.of("x"),
                    List.of(LogicalType.INT64),
                    List.of(bad),
                    writerAllocator,
                    metrics));
        assertThrows(
            IllegalArgumentException.class,
            () ->
                NestedArrowVectors.adapt(
                    List.of("x", "y"),
                    List.of(LIST_OF_STRUCT, LogicalType.of(LogicalTypeId.INT128)),
                    List.of(good, bad),
                    writerAllocator,
                    metrics));
        assertEquals(0, writerAllocator.getAllocatedMemory(), "no view exists");
        assertEquals(0, metrics.snapshot().arrowWrappers());
        // The failed adaptations left both publications owned by the caller.
        assertEquals(3, good.nodes().get(0).length());
        assertEquals(2, bad.nodes().get(0).length());
      }
    }
  }

  @Test
  void internalIdsAdaptAsTheExportIdStruct() throws IOException {
    try (DataChunk chunk = DataChunk.create(3, governor, scope)) {
      ValueVector ids =
          ValueVector.allocate(VectorLayout.internalId(true), 3, chunk.state(), governor, scope);
      chunk.setVector(0, ids);
      NestedTestValues.write(ids, list(new InternalId(1, 10), null, new InternalId(2, 20)));
      byte[] stream;
      try (NestedArrowVectors adapted =
          NestedArrowVectors.adapt(
              List.of("id"),
              List.of(LogicalType.INTERNAL_ID),
              List.of(NestedPublication.retain(ids)),
              writerAllocator,
              metrics)) {
        stream = write(adapted.root());
      }
      try (ArrowStreamReader reader =
          new ArrowStreamReader(new ByteArrayInputStream(stream), readerAllocator)) {
        assertTrue(reader.loadNextBatch());
        Field expected =
            new Field(
                "id",
                FieldType.nullable(ArrowType.Struct.INSTANCE),
                List.of(
                    new Field("offset", FieldType.notNullable(new ArrowType.Int(64, true)), null),
                    new Field("table", FieldType.notNullable(new ArrowType.Int(64, true)), null)));
        VectorSchemaRoot read = reader.getVectorSchemaRoot();
        assertEquals(new Schema(List.of(expected)), read.getSchema());
        StructVector struct = (StructVector) read.getVector(0);
        BigIntVector offsets = (BigIntVector) struct.getChild("offset");
        BigIntVector tables = (BigIntVector) struct.getChild("table");
        assertFalse(struct.isNull(0));
        assertTrue(struct.isNull(1));
        assertEquals(10, offsets.get(0));
        assertEquals(1, tables.get(0));
        assertEquals(20, offsets.get(2));
        assertEquals(2, tables.get(2));
      }
    }
  }

  @Test
  void typedNestedLeavesKeepTheirArrowTypes() throws IOException {
    LogicalType leaves =
        LogicalType.list(
            LogicalType.struct(
                List.of(
                    new StructField("f", LogicalType.of(LogicalTypeId.FLOAT)),
                    new StructField("d", LogicalType.of(LogicalTypeId.DOUBLE)),
                    new StructField("dt", LogicalType.DATE),
                    new StructField("u8", LogicalType.of(LogicalTypeId.UINT8)),
                    new StructField("u64", LogicalType.of(LogicalTypeId.UINT64)),
                    new StructField("big", LogicalType.of(LogicalTypeId.INT128)))));
    try (DataChunk chunk = DataChunk.create(2, governor, scope)) {
      ValueVector lists =
          NestedTestValues.vector(
              leaves,
              list(list(struct(1.5f, -2.25, 19_000, (byte) -1, -1L, null)), list()),
              chunk.state(),
              governor,
              scope);
      chunk.setVector(0, lists);
      ValueVector big = lists.child(0).child(5);
      big.setInt128(0, -2L, 0L);
      big.setNonNull(0);
      byte[] stream;
      try (NestedArrowVectors adapted =
          NestedArrowVectors.adapt(
              List.of("l"),
              List.of(leaves),
              List.of(NestedPublication.retain(lists)),
              writerAllocator,
              metrics)) {
        stream = write(adapted.root());
      }
      try (ArrowStreamReader reader =
          new ArrowStreamReader(new ByteArrayInputStream(stream), readerAllocator)) {
        assertTrue(reader.loadNextBatch());
        ListVector read = (ListVector) reader.getVectorSchemaRoot().getVector(0);
        StructVector entries = (StructVector) read.getDataVector();
        assertEquals(
            new ArrowType.FloatingPoint(
                org.apache.arrow.vector.types.FloatingPointPrecision.SINGLE),
            entries.getChild("f").getField().getType());
        assertEquals(1.5f, ((org.apache.arrow.vector.Float4Vector) entries.getChild("f")).get(0));
        assertEquals(-2.25, ((org.apache.arrow.vector.Float8Vector) entries.getChild("d")).get(0));
        assertEquals(
            19_000, ((org.apache.arrow.vector.DateDayVector) entries.getChild("dt")).get(0));
        assertEquals(
            (short) 255,
            ((org.apache.arrow.vector.UInt1Vector) entries.getChild("u8")).getObjectNoOverflow(0));
        assertEquals(
            new java.math.BigInteger("18446744073709551615"),
            ((org.apache.arrow.vector.UInt8Vector) entries.getChild("u64")).getObjectNoOverflow(0));
        assertEquals(
            new ArrowType.Decimal(38, 0, 128), entries.getChild("big").getField().getType());
        assertEquals(
            new java.math.BigDecimal(new java.math.BigInteger("18446744073709551614")),
            ((org.apache.arrow.vector.DecimalVector) entries.getChild("big")).getObject(0));
        assertEquals(0, read.getElementEndIndex(1) - read.getElementStartIndex(1));
      }
    }
  }

  @Test
  void aRecordBatchOutlivingCloseReleasesTheRetainsFromAnotherThread() throws Exception {
    MemoryScope batchScope = MemoryScope.create("nested-ipc-outlive", ScopeRole.WORKER);
    NestedArrowVectors adapted;
    try (DataChunk chunk = mixedChunk(batchScope)) {
      adapted = adaptAll(retainAll(chunk));
    } finally {
      batchScope.close();
    }
    ArrowRecordBatch outliving = new VectorUnloader(adapted.root()).getRecordBatch();
    adapted.close();
    assertFalse(adapted.retainsReleased(), "a referenced view keeps the retains open");
    assertTrue(metrics.snapshot().currentBytes() > 0, "the bytes stay alive and accounted");
    adapted.close();
    assertFalse(adapted.retainsReleased(), "a retried close neither fails nor frees early");

    Thread releaser = new Thread(outliving::close, "foreign-release");
    releaser.start();
    releaser.join(30_000);
    assertFalse(releaser.isAlive());
    assertTrue(adapted.retainsReleased(), "the last foreign release closed the retains");
    assertEquals(adapted.viewsCreated(), adapted.viewsReleased());
    assertEquals(0, metrics.snapshot().currentBytes(), "every retained byte returned");
    adapted.close();
    assertEquals(0, metrics.snapshot().currentBytes(), "exactly once");
  }

  @Test
  void malformedListsAndUnionsAreRejectedBeforeAnyRetain() {
    VectorLayout listLayout = VectorLayout.list(VectorLayout.fixedWidth(8, true), true);
    VectorLayout unionLayout =
        VectorLayout.denseUnion(
            List.of("i", "s"), List.of(VectorLayout.fixedWidth(8, true), VectorLayout.utf8(true)));
    try (DataChunk chunk = DataChunk.create(2, governor, scope)) {
      ValueVector lists = ValueVector.allocate(listLayout, 2, chunk.state(), governor, scope, 1);
      ValueVector unions = ValueVector.allocate(unionLayout, 2, chunk.state(), governor, scope, 1);
      chunk.setVector(0, lists);
      chunk.setVector(1, unions);
      lists.child(0).setBaseAndCount(0, 1);
      lists.setListOffset(1, 99);
      lists.setBaseAndCount(0, 1);
      unions.child(0).setBaseAndCount(0, 1);
      unions.setUnionRow(0, (byte) 0, 0);
      unions.setUnionRow(1, (byte) 0, 0);
      unions.setBaseAndCount(0, 2);
      MemoryMetrics.Snapshot before = metrics.snapshot();
      assertThrows(IllegalStateException.class, () -> NestedPublication.retain(lists));
      assertThrows(IllegalStateException.class, () -> NestedPublication.retain(unions));
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.leasesRetained(), after.leasesRetained(), "nothing was retained");
      assertEquals(before.currentBytes(), after.currentBytes());
      assertFalse(lists.hasExtraAuthority(), "no publication authority escaped");
      assertFalse(unions.hasExtraAuthority());
    }
  }

  @Test
  void aPublicationSuppliedTwiceFailsBeforeAnyViewOrTransfer() {
    try (DataChunk chunk = mixedChunk(scope)) {
      MemoryMetrics.Snapshot before = metrics.snapshot();
      try (NestedPublication shared = NestedPublication.retain(chunk.vector(0))) {
        assertThrows(
            IllegalArgumentException.class,
            () ->
                NestedArrowVectors.adapt(
                    List.of("a", "b"),
                    List.of(LIST_OF_STRUCT, LIST_OF_STRUCT),
                    List.of(shared, shared),
                    writerAllocator,
                    metrics));
        assertEquals(0, writerAllocator.getAllocatedMemory(), "no foreign view or wrapper");
        assertEquals(before.arrowWrappers(), metrics.snapshot().arrowWrappers());
        // The caller still owns the publication and its retains.
        assertEquals(6, shared.nodes().get(0).length());
      }
      assertEquals(before.currentBytes(), metrics.snapshot().currentBytes(), "nothing leaked");
      assertFalse(chunk.vector(0).hasExtraAuthority(), "every retain closed exactly once");
    }
  }

  private DataChunk mixedChunk(MemoryScope chunkScope) {
    DataChunk chunk = DataChunk.create(6, governor, chunkScope);
    try {
      chunk.setVector(
          0,
          NestedTestValues.vector(
              LIST_OF_STRUCT, LIST_OF_STRUCT_VALUES, chunk.state(), governor, chunkScope));
      chunk.setVector(
          1,
          NestedTestValues.vector(
              FIXED_LIST_OF_LIST, FIXED_LIST_OF_LIST_VALUES, chunk.state(), governor, chunkScope));
      chunk.setVector(
          2, NestedTestValues.vector(UNION, UNION_VALUES, chunk.state(), governor, chunkScope));
    } catch (RuntimeException | Error failure) {
      chunk.close();
      throw failure;
    }
    return chunk;
  }

  private static List<NestedPublication> retainAll(DataChunk chunk) {
    List<NestedPublication> publications = new ArrayList<>();
    try {
      for (int c = 0; c < NAMES.size(); c++) {
        publications.add(NestedPublication.retain(chunk.vector(c)));
      }
    } catch (RuntimeException | Error failure) {
      publications.forEach(NestedPublication::close);
      throw failure;
    }
    return publications;
  }

  private NestedArrowVectors adaptAll(List<NestedPublication> publications) {
    try {
      return NestedArrowVectors.adapt(
          NAMES,
          List.of(LIST_OF_STRUCT, FIXED_LIST_OF_LIST, UNION),
          publications,
          writerAllocator,
          metrics);
    } catch (RuntimeException | Error failure) {
      publications.forEach(NestedPublication::close);
      throw failure;
    }
  }

  private static byte[] write(VectorSchemaRoot root) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ArrowStreamWriter writer = new ArrowStreamWriter(root, null, out)) {
      writer.start();
      writer.writeBatch();
      writer.end();
    }
    return out.toByteArray();
  }

  /** Appends each node's {length, nullCount} and returns each slot's published bytes (or null). */
  private static List<List<byte[]>> capture(NestedPublication publication, List<long[]> nodes) {
    List<List<byte[]>> column = new ArrayList<>();
    for (NestedPublication.Node node : publication.nodes()) {
      nodes.add(new long[] {node.length(), node.nullCount()});
      List<byte[]> slots = new ArrayList<>();
      for (NestedPublication.Buffer buffer : node.buffers()) {
        if (buffer.retain() == null) {
          slots.add(null);
          continue;
        }
        byte[] bytes = new byte[Math.toIntExact(buffer.length())];
        try (RootAllocator reader = new RootAllocator(Long.MAX_VALUE)) {
          ArrowBuf view =
              ArrowForeignViews.view(
                  buffer.retain(), reader, buffer.offset(), bytes.length, () -> {});
          view.getBytes(0, bytes);
          view.close();
        }
        slots.add(bytes);
      }
      column.add(slots);
    }
    return column;
  }

  private static Schema expectedSchema() {
    Field struct =
        new Field(
            NestedArrowVectors.ITEM,
            FieldType.nullable(ArrowType.Struct.INSTANCE),
            List.of(
                leaf("a", new ArrowType.Int(64, true)),
                leaf("b", ArrowType.Utf8.INSTANCE),
                leaf("c", ArrowType.Bool.INSTANCE)));
    Field listOfStruct =
        new Field("ls", FieldType.nullable(ArrowType.List.INSTANCE), List.of(struct));
    Field innerList =
        new Field(
            NestedArrowVectors.ITEM,
            FieldType.nullable(ArrowType.List.INSTANCE),
            List.of(leaf(NestedArrowVectors.ITEM, new ArrowType.Int(32, true))));
    Field fixedListOfList =
        new Field("fl", FieldType.nullable(new ArrowType.FixedSizeList(2)), List.of(innerList));
    Field union =
        new Field(
            "u",
            FieldType.nullable(new ArrowType.Union(UnionMode.Dense, new int[] {0, 1, 2})),
            List.of(
                leaf("i", new ArrowType.Int(64, true)),
                leaf("s", ArrowType.Utf8.INSTANCE),
                new Field(
                    "l",
                    FieldType.nullable(ArrowType.List.INSTANCE),
                    List.of(leaf(NestedArrowVectors.ITEM, new ArrowType.Int(16, true))))));
    return new Schema(List.of(listOfStruct, fixedListOfList, union));
  }

  private static Field leaf(String name, ArrowType type) {
    return new Field(name, FieldType.nullable(type), null);
  }

  private static void assertColumnValues(VectorSchemaRoot root) {
    assertEquals(LIST_OF_STRUCT_VALUES, arrowValues(root.getVector(0)));
    assertEquals(FIXED_LIST_OF_LIST_VALUES, arrowValues(root.getVector(1)));
    assertEquals(UNION_EXPECTED, arrowValues(root.getVector(2)));
  }

  private static List<Object> arrowValues(FieldVector vector) {
    List<Object> values = new ArrayList<>();
    for (int row = 0; row < vector.getValueCount(); row++) {
      values.add(arrowValue(vector, row));
    }
    return values;
  }

  /** Reads an Arrow value into the {@link NestedTestValues} representation. */
  private static Object arrowValue(FieldVector vector, int row) {
    if (vector instanceof DenseUnionVector union) {
      byte tag = union.getTypeId(row);
      Object value = arrowValue((FieldVector) union.getVectorByType(tag), union.getOffset(row));
      return value == null ? null : union(tag, value);
    }
    if (vector.isNull(row)) {
      return null;
    }
    if (vector instanceof ListVector listVector) {
      int start = listVector.getOffsetBuffer().getInt((long) row * Integer.BYTES);
      int end = listVector.getOffsetBuffer().getInt((long) (row + 1) * Integer.BYTES);
      List<Object> elements = new ArrayList<>();
      for (int e = start; e < end; e++) {
        elements.add(arrowValue(listVector.getDataVector(), e));
      }
      return elements;
    }
    if (vector instanceof FixedSizeListVector fixed) {
      int size = fixed.getListSize();
      List<Object> elements = new ArrayList<>();
      for (int k = 0; k < size; k++) {
        elements.add(arrowValue(fixed.getDataVector(), row * size + k));
      }
      return elements;
    }
    if (vector instanceof StructVector structVector) {
      List<Object> fields = new ArrayList<>();
      for (FieldVector child : structVector.getChildrenFromFields()) {
        fields.add(arrowValue(child, row));
      }
      return new NestedTestValues.Struct(fields);
    }
    if (vector instanceof VarCharVector strings) {
      return new String(strings.get(row), StandardCharsets.UTF_8);
    }
    return vector.getObject(row);
  }

  private static void preorder(FieldVector vector, List<FieldVector> order) {
    order.add(vector);
    for (FieldVector child : vector.getChildrenFromFields()) {
      preorder(child, order);
    }
  }

  private static void preorder(ValueVector vector, List<ValueVector> order) {
    order.add(vector);
    for (int i = 0; i < vector.childCount(); i++) {
      preorder(vector.child(i), order);
    }
  }

  private static boolean isValiditySlot(VectorLayout layout, int slot) {
    return slot == 0 && layout.form() != VectorLayout.Form.DENSE_UNION;
  }

  /** The address of the vector segment that publication slot {@code slot} retained. */
  private static long sourceAddress(ValueVector vector, int slot) {
    VectorLayout layout = vector.layout();
    return switch (layout.form()) {
      case DENSE_UNION ->
          slot == 0 ? vector.dataSnapshot().address() : vector.offsetData().address();
      case FIXED_WIDTH, BOOLEAN ->
          slot == 0 ? vector.validitySegment().address() : vector.dataSnapshot().address();
      case UTF8 ->
          switch (slot) {
            case 0 -> vector.validitySegment().address();
            case 1 -> vector.offsetData().address();
            default -> vector.dataSnapshot().address();
          };
      case LIST -> slot == 0 ? vector.validitySegment().address() : vector.offsetData().address();
      case FIXED_LIST, STRUCT -> vector.validitySegment().address();
      case INTERNAL_ID, UNSUPPORTED -> throw new AssertionError(layout.toString());
    };
  }

  /**
   * The read vector has the layout's Arrow vector kind and buffer kinds, and its buffers hold the
   * published bytes: validity bits within the node length, every other buffer byte for byte.
   */
  private static void assertPhysicalForm(
      VectorLayout layout, FieldVector read, List<byte[]> published) {
    List<BufferType> kinds = TypeLayout.getTypeLayout(read.getField().getType()).getBufferTypes();
    switch (layout.form()) {
      case FIXED_WIDTH -> {
        Class<?> kind =
            switch (layout.byteWidth()) {
              case 1 -> TinyIntVector.class;
              case 2 -> SmallIntVector.class;
              case 4 -> IntVector.class;
              default -> BigIntVector.class;
            };
        assertInstanceOf(kind, read);
        assertEquals(List.of(BufferType.VALIDITY, BufferType.DATA), kinds);
      }
      case BOOLEAN -> {
        assertInstanceOf(BitVector.class, read);
        assertEquals(List.of(BufferType.VALIDITY, BufferType.DATA), kinds);
      }
      case UTF8 -> {
        assertInstanceOf(VarCharVector.class, read);
        assertEquals(List.of(BufferType.VALIDITY, BufferType.OFFSET, BufferType.DATA), kinds);
      }
      case LIST -> {
        assertInstanceOf(ListVector.class, read);
        assertEquals(List.of(BufferType.VALIDITY, BufferType.OFFSET), kinds);
      }
      case FIXED_LIST -> {
        assertInstanceOf(FixedSizeListVector.class, read);
        assertEquals(List.of(BufferType.VALIDITY), kinds);
      }
      case STRUCT -> {
        assertInstanceOf(StructVector.class, read);
        assertEquals(List.of(BufferType.VALIDITY), kinds);
      }
      case DENSE_UNION -> {
        assertInstanceOf(DenseUnionVector.class, read);
        assertEquals(List.of(BufferType.TYPE, BufferType.OFFSET), kinds);
      }
      case INTERNAL_ID, UNSUPPORTED -> throw new AssertionError(layout.toString());
    }
    List<ArrowBuf> buffers = read.getFieldBuffers();
    assertEquals(published.size(), buffers.size(), "buffer slots of " + layout);
    int length = read.getValueCount();
    for (int s = 0; s < published.size(); s++) {
      byte[] bytes = published.get(s);
      if (bytes == null) {
        continue;
      }
      ArrowBuf buffer = buffers.get(s);
      if (isValiditySlot(layout, s)) {
        for (int bit = 0; bit < length; bit++) {
          int expected = (bytes[bit >>> 3] >>> (bit & 7)) & 1;
          int actual = (buffer.getByte(bit >>> 3) >>> (bit & 7)) & 1;
          assertEquals(expected, actual, layout + " validity bit " + bit);
        }
      } else {
        for (int i = 0; i < bytes.length; i++) {
          assertEquals(bytes[i], buffer.getByte(i), layout + " slot " + s + " byte " + i);
        }
      }
    }
  }
}
