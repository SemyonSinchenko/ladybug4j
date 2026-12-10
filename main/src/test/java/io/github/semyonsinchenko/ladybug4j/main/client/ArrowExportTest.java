package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.ResultHolder;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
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
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.UInt1Vector;
import org.apache.arrow.vector.UInt2Vector;
import org.apache.arrow.vector.UInt4Vector;
import org.apache.arrow.vector.UInt8Vector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The result export core over in-memory result batches: the type mapping and its coverage, the
 * token lifetime of {@link ExportedResult}, one Arrow array per result batch round-tripped through
 * Arrow Java's C Data importer, per-batch buffers, the Boolean copy counted per batch, and the
 * per-batch allocation budget.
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
            "result test",
            limit,
            0,
            new MemoryMetrics(),
            SegmentLifetimeMode.RESULT_STREAM_REGION,
            null),
        "result test");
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

  /** A mixed batch {@code seed} of {@code rows} rows; every seventh row has nulls. */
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

  /** The batches of {@code batches}, in order, under the test holder. */
  private List<ResultBatch> batches(List<List<Object[]>> batches) {
    return ResultBatches.of(MIXED_NAMES, MIXED_TYPES, batches, holder);
  }

  /** The stream over {@code batches}; releasing it closes the batches it never handed out. */
  private ResultStreamReader stream(List<ResultBatch> batches) {
    return stream(MIXED_NAMES, MIXED_TYPES, batches);
  }

  private ResultStreamReader stream(
      List<String> names, List<LogicalTypeId> types, List<ResultBatch> batches) {
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    return ArrowExport.resultStream(
        names,
        complete(types),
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

  /** The complete types of scalar type IDs. */
  static List<LogicalType> complete(List<LogicalTypeId> types) {
    List<LogicalType> complete = new ArrayList<>(types.size());
    for (LogicalTypeId type : types) {
      complete.add(LogicalType.of(type));
    }
    return complete;
  }

  /** Exports {@code reader} into a fresh consumer stream and commits it. */
  private static void export(ResultStreamReader reader, ArrowArrayStream stream) {
    Data.exportArrayStream(ArrowExport.allocator(), reader, stream);
    reader.export().commit();
  }

  /** Every row of {@code batches} as Java values, read before they are handed to the export. */
  private static List<Object[]> values(List<ResultBatch> batches) {
    List<Object[]> rows = new ArrayList<>();
    for (ResultBatch batch : batches) {
      for (int row = 0; row < batch.rowCount(); row++) {
        Object[] values = new Object[batch.columnCount()];
        for (int c = 0; c < values.length; c++) {
          values[c] =
              batch.isNull(row, c)
                  ? null
                  : switch (batch.columnType(c)) {
                    case BOOL -> batch.getBoolean(row, c);
                    case STRING -> batch.getString(row, c);
                    case INTERNAL_ID -> batch.getInternalId(row, c);
                    case DOUBLE, FLOAT -> batch.getDouble(row, c);
                    case INT128 -> batch.getBigInteger(row, c);
                    default -> batch.getLong(row, c);
                  };
        }
        rows.add(values);
      }
    }
    return rows;
  }

  // Mapping

  @Test
  void theMixedSchemaHasTheSpecifiedFormats() throws IOException {
    List<ResultBatch> batches = batches(List.of(mixed(3, 1)));
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        ArrowSchema schema = ArrowSchema.allocateNew(consumer)) {
      export(stream(batches), stream);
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

  private static final List<LogicalTypeId> NUMERIC_TYPES =
      List.of(
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8,
          LogicalTypeId.DOUBLE,
          LogicalTypeId.FLOAT);
  private static final List<String> NUMERIC_NAMES =
      List.of("i16", "i8", "u64", "u32", "u16", "u8", "f64", "f32");

  @Test
  void narrowUnsignedAndFloatingColumnsRoundTripWithTheirFormats() throws IOException {
    int rows = 300;
    Short[] i16 = new Short[rows];
    Byte[] i8 = new Byte[rows];
    Long[] u64 = new Long[rows];
    Integer[] u32 = new Integer[rows];
    Short[] u16 = new Short[rows];
    Byte[] u8 = new Byte[rows];
    Double[] f64 = new Double[rows];
    Float[] f32 = new Float[rows];
    for (int i = 0; i < rows; i++) {
      boolean isNull = i % 11 == 4;
      i16[i] = isNull ? null : (short) (i - 150);
      i8[i] = isNull ? null : (byte) (i - 128);
      u64[i] = isNull ? null : -1L - i;
      u32[i] = isNull ? null : -1 - i;
      u16[i] = isNull ? null : (short) (0xFFFF - i);
      u8[i] = isNull ? null : (byte) (0xFF - i);
      f64[i] = isNull ? null : i * 0.5 - 7;
      f32[i] = isNull ? null : i * 0.25f;
    }
    List<ResultBatch> batches =
        ResultBatches.of(
            NUMERIC_NAMES,
            NUMERIC_TYPES,
            List.of(List.of(i16, i8, u64, u32, u16, u8, f64, f32)),
            holder);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(NUMERIC_NAMES, NUMERIC_TYPES, batches), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        List<String> formats = new ArrayList<>();
        for (Field field : reader.getVectorSchemaRoot().getSchema().getFields()) {
          formats.add(format(field.getType()));
        }
        assertEquals(List.of("s", "c", "L", "I", "S", "C", "g", "f"), formats);
        assertTrue(reader.loadNextBatch());
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        assertEquals(rows, root.getRowCount());
        for (int i = 0; i < rows; i++) {
          if (i16[i] == null) {
            for (FieldVector vector : root.getFieldVectors()) {
              assertTrue(vector.isNull(i));
            }
            continue;
          }
          assertEquals(i16[i], ((SmallIntVector) root.getVector(0)).get(i));
          assertEquals(i8[i], ((TinyIntVector) root.getVector(1)).get(i));
          assertEquals(u64[i], ((UInt8Vector) root.getVector(2)).get(i));
          assertEquals(u32[i], ((UInt4Vector) root.getVector(3)).get(i));
          assertEquals((char) (short) u16[i], ((UInt2Vector) root.getVector(4)).get(i));
          assertEquals(u8[i], ((UInt1Vector) root.getVector(5)).get(i));
          assertEquals(f64[i], ((Float8Vector) root.getVector(6)).get(i));
          assertEquals(f32[i], ((Float4Vector) root.getVector(7)).get(i));
        }
        assertFalse(reader.loadNextBatch());
      }
    }
  }

  private static String format(ArrowType type) {
    return switch (type) {
      case ArrowType.Int integer ->
          switch (integer.getBitWidth()) {
            case 64 -> integer.getIsSigned() ? "l" : "L";
            case 32 -> integer.getIsSigned() ? "i" : "I";
            case 16 -> integer.getIsSigned() ? "s" : "S";
            default -> integer.getIsSigned() ? "c" : "C";
          };
      case ArrowType.FloatingPoint floating ->
          floating.getPrecision() == FloatingPointPrecision.DOUBLE ? "g" : "f";
      case ArrowType.Date _ -> "tdD";
      case ArrowType.Decimal decimal ->
          "d:" + decimal.getPrecision() + "," + decimal.getScale() + "/" + decimal.getBitWidth();
      case ArrowType.Bool _ -> "b";
      case ArrowType.LargeUtf8 _ -> "U";
      case ArrowType.Struct _ -> "+s";
      default -> type.toString();
    };
  }

  @Test
  void int128ExportsAsDecimal128WithoutACopy() throws IOException {
    BigInteger min = BigInteger.ONE.shiftLeft(127).negate();
    BigInteger max = BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);
    BigInteger[] values = {min, max, null, BigInteger.ONE.shiftLeft(64).add(BigInteger.TWO)};
    List<String> names = List.of("big");
    List<LogicalTypeId> types = List.of(LogicalTypeId.INT128);
    assertEquals("d:38,0", ArrowExport.mapping(LogicalTypeId.INT128).format());
    assertEquals(ArrowExport.Copy.ZERO_COPY, ArrowExport.mapping(LogicalTypeId.INT128).copy());
    List<ResultBatch> batches =
        ResultBatches.of(names, types, List.of(List.<Object[]>of(values)), holder);
    List<Object[]> expected = values(batches);
    ResultBatch.Published published = batches.getFirst().publish();
    long valuesAddress = published.columns().getFirst().values().segment().address();
    for (PublicationRetain retain : published.retains()) {
      retain.close();
    }
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(names, types, batches), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        Field field = reader.getVectorSchemaRoot().getSchema().getFields().getFirst();
        assertEquals("d:38,0/128", format(field.getType()));
        assertTrue(reader.loadNextBatch());
        DecimalVector imported = (DecimalVector) reader.getVectorSchemaRoot().getVector(0);
        assertEquals(valuesAddress, imported.getDataBuffer().memoryAddress());
        assertEquals(values.length, imported.getValueCount());
        for (int i = 0; i < values.length; i++) {
          if (values[i] == null) {
            assertTrue(imported.isNull(i));
            assertNull(expected.get(i)[0]);
          } else {
            assertEquals(values[i], imported.getObject(i).toBigIntegerExact(), "row " + i);
            assertEquals(values[i], expected.get(i)[0], "Java accessor row " + i);
          }
        }
        assertFalse(reader.loadNextBatch());
      }
    }
    assertEquals(0, memory.status().exportCopiedBytes());
  }

  /**
   * Change 123, scenario "Decimals of every physical width": every precision exports as {@code
   * decimal128(p, s)}; precision 38 crosses as views, and each narrower column records its widened
   * bytes under the decimal-widening copy reason, also in the memory status.
   */
  @Test
  void decimalsOfEveryPhysicalWidthExportAsDecimal128() throws IOException {
    List<String> names = List.of("d4", "d9", "d18", "d38");
    List<LogicalType> types =
        List.of(
            LogicalType.decimal(4, 2),
            LogicalType.decimal(9, 0),
            LogicalType.decimal(18, 3),
            LogicalType.decimal(38, 10));
    BigInteger max38 = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    Object[] d4 = {(short) -9999, (short) 9999, (short) 0, (short) -1, null};
    Object[] d9 = {-999_999_999, 999_999_999, 0, -1, null};
    Object[] d18 = {-999_999_999_999_999_999L, 999_999_999_999_999_999L, 0L, -1L, null};
    Object[] d38 = {max38.negate(), max38, BigInteger.ZERO, BigInteger.ONE.negate(), null};
    int rows = d4.length;
    List<ResultBatch> batches =
        ResultBatches.ofTypes(names, types, List.of(List.of(d4, d9, d18, d38)), holder);
    List<List<BigDecimal>> expected = new ArrayList<>();
    for (int c = 0; c < types.size(); c++) {
      List<BigDecimal> column = new ArrayList<>();
      for (int row = 0; row < rows; row++) {
        column.add(
            batches.getFirst().isNull(row, c) ? null : batches.getFirst().getBigDecimal(row, c));
      }
      expected.add(column);
    }
    assertEquals(new BigDecimal("-99.99"), expected.get(0).get(0));
    assertEquals(new BigDecimal("-999999999999999.999"), expected.get(2).get(0));
    assertEquals(new BigDecimal(max38, 10), expected.get(3).get(1));
    ResultBatch.Published published = batches.getFirst().publish();
    long d38Address = published.columns().get(3).values().segment().address();
    for (PublicationRetain retain : published.retains()) {
      retain.close();
    }
    long wideningBefore = holder.governor().metrics().snapshot().decimalWideningCopyBytes();
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    ResultStreamReader reader =
        ArrowExport.resultStream(
            names, types, left::pollFirst, () -> left.forEach(ResultBatch::close), holder, memory);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(reader, stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        List<String> formats = new ArrayList<>();
        for (Field field : imported.getVectorSchemaRoot().getSchema().getFields()) {
          formats.add(format(field.getType()));
        }
        assertEquals(List.of("d:4,2/128", "d:9,0/128", "d:18,3/128", "d:38,10/128"), formats);
        assertTrue(imported.loadNextBatch());
        for (int c = 0; c < types.size(); c++) {
          DecimalVector vector = (DecimalVector) imported.getVectorSchemaRoot().getVector(c);
          for (int row = 0; row < rows; row++) {
            assertEquals(expected.get(c).get(row), vector.getObject(row), names.get(c) + " " + row);
          }
        }
        assertEquals(
            d38Address,
            ((DecimalVector) imported.getVectorSchemaRoot().getVector(3))
                .getDataBuffer()
                .memoryAddress(),
            "precision 38 is zero-copy");
        assertFalse(imported.loadNextBatch());
      }
    }
    long widened = 3L * rows * 16;
    assertEquals(
        widened,
        holder.governor().metrics().snapshot().decimalWideningCopyBytes() - wideningBefore);
    assertEquals(widened, memory.status().exportCopiedBytes());
    assertEquals(0, memory.status().exportInteropCopyBytes());
  }

  /** Change 123, scenario "UINT128 is not exportable". */
  @Test
  void uint128IsNotExportable() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () ->
                ArrowExport.requireExportable(
                    List.of("s"), List.of(LogicalType.of(LogicalTypeId.UINT128))));
    assertEquals("LBJ-main-arrow-export-type", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("UINT128"), failure.getMessage());
  }

  @Test
  void everyTypeThatCanReachAResultColumnHasAMapping() {
    List<LogicalTypeId> exportable = new ArrayList<>();
    for (LogicalTypeId type : LogicalTypeId.values()) {
      boolean projectable =
          type.support() == TypeSupport.SCAN || type.support() == TypeSupport.QUERY;
      boolean vectorLayout =
          type.physicalType() != null
              && VectorLayout.forPhysicalType(type.physicalType()).form()
                  != VectorLayout.Form.UNSUPPORTED;
      // Change 123, I1: UINT128 reaches result columns but has no export, as in native.
      if (projectable && vectorLayout && type != LogicalTypeId.UINT128) {
        assertNotNull(ArrowExport.mapping(type), type + " reaches result columns");
      }
      if (ArrowExport.mapping(type) != null) {
        exportable.add(type);
      }
    }
    // Change 121 adds SERIAL, exported as int64; change 123 adds DECIMAL as decimal128(p, s);
    // change 124 adds the five timestamp types; change 144 adds INTERVAL as month_day_nano;
    // change 158 adds BLOB, UUID and JSON.
    assertEquals(26, exportable.size(), exportable.toString());
    assertNull(ArrowExport.mapping(LogicalTypeId.UINT128));
  }

  @Test
  void anUnmappedTypeFailsBeforeAnythingIsAllocated() {
    for (LogicalTypeId type : LogicalTypeId.values()) {
      // A type that needs extra information has no bare-ID form; nested ones are mapped by shape.
      if (ArrowExport.mapping(type) != null || needsExtraInformation(type)) {
        continue;
      }
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () ->
                  ArrowExport.resultStream(
                      List.of("ok", "bad"),
                      List.of(LogicalType.INT64, LogicalType.of(type)),
                      () -> fail("a batch was taken before the type check"),
                      () -> {},
                      holder,
                      memory));
      assertEquals("LBJ-main-arrow-export-type", failure.diagnosticId());
      assertTrue(failure.getMessage().contains(type.name()), failure.getMessage());
      assertTrue(failure.getMessage().contains("'bad'"), failure.getMessage());
    }
    assertEquals(List.of("result test"), holderNames());
  }

  private static boolean needsExtraInformation(LogicalTypeId type) {
    try {
      LogicalType.of(type);
      return false;
    } catch (IllegalArgumentException needsMore) {
      return true;
    }
  }

  private List<String> holderNames() {
    List<String> names = new ArrayList<>();
    for (MemoryStatus.HolderStatus status : memory.status().holders()) {
      names.add(status.name());
    }
    return names;
  }

  // Lifetime

  /** A source that counts its releases and yields nothing. */
  private static final class CountingSource implements BatchSource {
    final AtomicInteger releases = new AtomicInteger();

    @Override
    public ResultStreamReader.Table next(ExportedResult.Batch into) {
      return null;
    }

    @Override
    public void release() {
      releases.incrementAndGet();
    }
  }

  @Test
  void theSourceIsReleasedOnceAndTheHolderClosesOnlyAfterTheLastRelease() {
    int[][] orders = permutations(4);
    for (int[] order : orders) {
      ResultHolder local = holder(memory, 1L << 20);
      local.acquire();
      CountingSource source = new CountingSource();
      ExportedResult export = new ExportedResult(memory, source, local, ArrowExport.allocator());
      ExportedResult.Batch batch = export.begin();
      PublicationRetain retain = batch.allocate(64).retain();
      ArrowBuf[] views = {
        batch.view(retain, 0, 8), batch.view(retain, 8, 8), batch.view(retain, 16, 48)
      };
      batch.built();
      // Arrow keeps references of its own; the last one decides.
      ArrowBuf extra = views[2].getReferenceManager().retain(views[2], ArrowExport.allocator());
      extra.close();
      export.commit();
      local.release();
      for (int step = 0; step < order.length; step++) {
        assertFalse(local.isClosed(), "closed before the last release");
        assertFalse(export.isClosed());
        if (order[step] == 3) {
          export.streamReleased();
          export.streamReleased();
          assertEquals(1, source.releases.get(), "the stream's release lets go of the source");
        } else {
          views[order[step]].close();
        }
      }
      assertEquals(1, source.releases.get(), "released exactly once");
      assertTrue(export.isClosed());
      assertTrue(local.isClosed(), "the holder closed with the last release");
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
  void aReleaseFailureInACallbackIsCountedAndNeverThrown() {
    holder.acquire();
    ExportedResult export =
        new ExportedResult(
            memory,
            new BatchSource() {
              @Override
              public ResultStreamReader.Table next(ExportedResult.Batch into) {
                return null;
              }

              @Override
              public void release() {
                throw new IllegalStateException("injected release failure");
              }
            },
            holder,
            ArrowExport.allocator());
    ExportedResult.Batch batch = export.begin();
    ArrowBuf view = batch.view(batch.allocate(8).retain(), 0, 8);
    batch.built();
    export.commit();
    export.streamReleased();
    view.close();
    assertTrue(export.isClosed());
    assertEquals(1, memory.releaseFailures());
    holder.release();
    // The failure is the test's own; reset the expectation of the after-each check.
    assertEquals(List.of(), memory.close());
    memory = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(5));
    holder = holder(memory, 1L << 30);
  }

  @Test
  void anAbandonedExportLeavesTheSourceWithItsCaller() {
    holder.acquire();
    CountingSource source = new CountingSource();
    ExportedResult export = new ExportedResult(memory, source, holder, ArrowExport.allocator());
    export.allocate(8);
    export.abandon(false);
    assertTrue(export.isClosed());
    assertEquals(0, source.releases.get());
    assertEquals(List.of("result test"), holderNames());
    // Change 135.20: the export's buffer is a closed slice until the region closes.
    assertEquals(0, holder.governor().resultRegion().openMemberBytes());
    holder.release();
    assertEquals(0, holder.governor().outstandingBytes());
  }

  // Batches

  @Test
  void everyResultBatchIsOneArrayWithItsOwnStringBuffers() throws IOException {
    List<ResultBatch> batches =
        batches(List.of(mixed(70, 1), mixed(16_384, 3), mixed(100, 2), mixed(5, 4)));
    List<Object[]> expected = values(batches);
    long totalStringBytes = 0;
    for (Object[] row : expected) {
      if (row[4] != null) {
        totalStringBytes += ((String) row[4]).getBytes(StandardCharsets.UTF_8).length;
      }
    }
    List<Integer> batchSizes = new ArrayList<>();
    long dataLengths = 0;
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(batches), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        int row = 0;
        while (reader.loadNextBatch()) {
          batchSizes.add(root.getRowCount());
          LargeVarCharVector text = (LargeVarCharVector) root.getVector("text");
          assertEquals(0L, text.getOffsetBuffer().getLong(0), "offsets start at zero");
          long last = text.getOffsetBuffer().getLong(8L * root.getRowCount());
          assertEquals(last, text.getDataBuffer().capacity(), "only this batch's bytes");
          dataLengths += text.getDataBuffer().capacity();
          for (int i = 0; i < root.getRowCount(); i++, row++) {
            assertRow(expected.get(row), row, root, i);
          }
        }
        assertEquals(expected.size(), row);
      }
    }
    assertEquals(List.of(70, 16_384, 100, 5), batchSizes);
    assertEquals(totalStringBytes, dataLengths, "the batches' bytes sum to the column's bytes");
  }

  private static void assertRow(Object[] expected, int row, VectorSchemaRoot root, int i) {
    for (int c = 0; c < MIXED_TYPES.size(); c++) {
      FieldVector vector = root.getVector(c);
      String where = "row " + row + " column " + MIXED_NAMES.get(c);
      assertEquals(expected[c] == null, vector.isNull(i), where);
      if (expected[c] == null) {
        continue;
      }
      switch (vector) {
        case BigIntVector longs -> assertEquals(expected[c], longs.get(i), where);
        case IntVector ints -> assertEquals(expected[c], (long) ints.get(i), where);
        case DateDayVector dates -> assertEquals(expected[c], (long) dates.get(i), where);
        case BitVector bits -> assertEquals(expected[c], bits.get(i) == 1, where);
        case LargeVarCharVector strings ->
            assertEquals(expected[c], new String(strings.get(i), StandardCharsets.UTF_8), where);
        case StructVector struct -> {
          InternalId id = (InternalId) expected[c];
          assertEquals(id.offset(), ((BigIntVector) struct.getChild("offset")).get(i), where);
          assertEquals(id.tableId(), ((BigIntVector) struct.getChild("table")).get(i), where);
        }
        default -> fail("unexpected vector " + vector);
      }
    }
  }

  @Test
  void anEmptyResultYieldsTheSchemaAndThenTheEnd() throws IOException {
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(List.of()), stream);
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
    List<ResultBatch> batches = batches(List.of(List.of(columns)));
    List<Object[]> expected = values(batches);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(batches), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        assertTrue(reader.loadNextBatch());
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        assertEquals(100, root.getVector("text").getNullCount());
        assertEquals(100, root.getVector("i64").getNullCount());
        for (int i = 0; i < 100; i++) {
          assertRow(expected.get(i), i, root, i);
        }
        assertFalse(reader.loadNextBatch());
      }
    }
  }

  @Test
  void theValidityTailOfA70RowColumnIsZero() throws IOException {
    List<ResultBatch> batches = batches(List.of(mixed(70, 1)));
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(batches), stream);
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

  // Stream errors and the single consumer

  @Test
  @org.junit.jupiter.api.Timeout(60)
  void aConcurrentBatchRequestFailsAtOnceAndLeavesTheWaitingOneAlone() throws Exception {
    List<ResultBatch> batches = batches(List.of(mixed(70, 1)));
    java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    ResultStreamReader reader =
        ArrowExport.resultStream(
            MIXED_NAMES,
            complete(MIXED_TYPES),
            () -> {
              entered.countDown();
              try {
                assertTrue(release.await(30, java.util.concurrent.TimeUnit.SECONDS));
              } catch (InterruptedException interrupted) {
                throw new IllegalStateException(interrupted);
              }
              return left.pollFirst();
            },
            () -> {},
            holder,
            memory);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        org.apache.arrow.c.ArrowArray first = org.apache.arrow.c.ArrowArray.allocateNew(consumer);
        org.apache.arrow.c.ArrowArray second =
            org.apache.arrow.c.ArrowArray.allocateNew(consumer)) {
      export(reader, stream);
      java.util.concurrent.CompletableFuture<Void> waiting =
          java.util.concurrent.CompletableFuture.runAsync(
              () -> {
                try {
                  stream.getNext(first);
                } catch (IOException failure) {
                  throw new java.io.UncheckedIOException(failure);
                }
              });
      assertTrue(entered.await(30, java.util.concurrent.TimeUnit.SECONDS));
      IOException concurrent = assertThrows(IOException.class, () -> stream.getNext(second));
      assertTrue(
          concurrent.getMessage().contains("message=" + ClientErrorCodes.INVALID_STATE),
          concurrent.getMessage());
      assertEquals(0, second.snapshot().release, "the failed request handed out no array");
      release.countDown();
      waiting.get(30, java.util.concurrent.TimeUnit.SECONDS);
      assertTrue(first.snapshot().release != 0, "the waiting request got its batch");
      first.release();
      stream.release();
    }
  }

  @Test
  void aFailureAfterTheFirstBatchFailsEveryLaterRequestWithItsDiagnostic() throws IOException {
    List<ResultBatch> batches = batches(List.of(mixed(70, 1)));
    List<Object[]> expected = values(batches);
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException evaluation =
        io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException.failed(
            new ArithmeticException("division by zero"), 3, 0);
    ResultStreamReader reader =
        ArrowExport.resultStream(
            MIXED_NAMES,
            complete(MIXED_TYPES),
            () -> {
              ResultBatch next = left.pollFirst();
              if (next == null) {
                throw evaluation;
              }
              return next;
            },
            () -> {},
            holder,
            memory);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(reader, stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        assertTrue(imported.loadNextBatch());
        VectorSchemaRoot root = imported.getVectorSchemaRoot();
        for (int i = 0; i < 2; i++) {
          IOException failure = assertThrows(IOException.class, imported::loadNextBatch);
          assertTrue(
              failure
                  .getMessage()
                  .contains("message=" + evaluation.diagnosticId() + ": operator 3"),
              failure.getMessage());
        }
        assertRow(expected.get(0), 0, root, 0);
      }
    }
  }

  // Copies

  @Test
  void theBooleanCopyIsCountedPerBatchAsItIsHandedOut() throws IOException {
    List<ResultBatch> batches = batches(List.of(mixed(70, 1), mixed(16_384, 2), mixed(3, 3)));
    long[] packed = {(70 + 7) / 8, 16_384 / 8, 1};
    ResultStreamReader reader = stream(batches);
    assertEquals(0, holder.governor().metrics().snapshot().interopCopyBytes());
    assertEquals(0, memory.status().exportInteropCopyBytes(), "reported once handed out");
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(reader, stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        long expected = 0;
        for (long bytes : packed) {
          assertTrue(imported.loadNextBatch());
          expected += bytes;
          assertEquals(expected, holder.governor().metrics().snapshot().interopCopyBytes());
          assertEquals(expected, memory.status().exportInteropCopyBytes());
        }
        assertFalse(imported.loadNextBatch());
      }
    }
    long total = packed[0] + packed[1] + packed[2];
    MemoryStatus status = memory.status();
    assertEquals(total, status.exportInteropCopyBytes());
    assertEquals(total, status.exportCopiedBytes(), "the Boolean packing is the only copy");
  }

  @Test
  void anAbandonedExportReportsNoCopies() {
    List<ResultBatch> batches = batches(List.of(mixed(70, 1)));
    stream(batches).export().abandon(false);
    assertEquals(0, memory.status().exportCopiedBytes());
    for (ResultBatch batch : batches) {
      batch.close();
    }
  }

  @Test
  void everyExportedBufferLiesInsideABatchBufferOrAnExportBitmap() throws IOException {
    List<ResultBatch> batches = batches(List.of(mixed(70, 1), mixed(16_384, 2)));
    // The batches' own allocations: never a page-cache frame or a mapped file.
    List<long[]> owned = new ArrayList<>();
    for (ResultBatch batch : batches) {
      ResultBatch.Published published = batch.publish();
      for (PublicationRetain retain : published.retains()) {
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
        while (imported.loadNextBatch()) {
          for (FieldVector vector : root.getFieldVectors()) {
            List<FieldVector> all = new ArrayList<>(List.of(vector));
            all.addAll(vector.getChildrenFromFields());
            for (FieldVector part : all) {
              List<ArrowBuf> buffers = part.getFieldBuffers();
              for (int b = 0; b < buffers.size(); b++) {
                ArrowBuf buffer = buffers.get(b);
                boolean exportBitmap =
                    part instanceof BitVector && b == 1 || part != vector && b == 0;
                if (buffer.capacity() > 0 && !exportBitmap) {
                  assertInside(owned, buffer, part.getName());
                  checked++;
                }
              }
            }
          }
        }
      }
    }
    assertTrue(checked > 0);
  }

  private static void assertInside(List<long[]> owned, ArrowBuf buffer, String vector) {
    long start = buffer.memoryAddress();
    long end = start + buffer.capacity();
    for (long[] range : owned) {
      if (start >= range[0] && end <= range[1]) {
        return;
      }
    }
    fail("a buffer of " + vector + " lies outside every result batch buffer");
  }

  @Test
  void int64StringAndIdExportsAreWholeBatchViews() throws IOException {
    List<String> names = List.of("i64", "text", "id");
    List<LogicalTypeId> types =
        List.of(LogicalTypeId.INT64, LogicalTypeId.STRING, LogicalTypeId.INTERNAL_ID);
    List<List<Object[]>> values = new ArrayList<>();
    for (int b = 0; b < 2; b++) {
      List<Object[]> all = mixed(b == 0 ? 16_384 : 9, b);
      values.add(List.of(all.get(0), all.get(4), all.get(5)));
    }
    List<ResultBatch> batches = ResultBatches.of(names, types, values, holder);
    List<long[]> addresses = new ArrayList<>();
    for (ResultBatch batch : batches) {
      ResultBatch.Published published = batch.publish();
      ResultBatch.PublishedColumn longs = published.columns().get(0);
      ResultBatch.PublishedColumn strings = published.columns().get(1);
      ResultBatch.PublishedColumn ids = published.columns().get(2);
      addresses.add(
          new long[] {
            longs.values().segment().address(),
            longs.validity().segment().address(),
            strings.offsets().segment().address(),
            strings.bytes().segment().address(),
            ids.offsets().segment().address(),
            ids.values().segment().address()
          });
      for (PublicationRetain retain : published.retains()) {
        retain.close();
      }
    }
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(names, types, batches), stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = imported.getVectorSchemaRoot();
        int batch = 0;
        while (imported.loadNextBatch()) {
          long[] expected = addresses.get(batch++);
          BigIntVector values64 = (BigIntVector) root.getVector("i64");
          assertEquals(expected[0], values64.getDataBuffer().memoryAddress());
          assertEquals(expected[1], values64.getValidityBuffer().memoryAddress());
          LargeVarCharVector text = (LargeVarCharVector) root.getVector("text");
          assertEquals(expected[2], text.getOffsetBuffer().memoryAddress());
          assertEquals(expected[3], text.getDataBuffer().memoryAddress());
          StructVector id = (StructVector) root.getVector("id");
          assertEquals(
              expected[4], ((BigIntVector) id.getChild("offset")).getDataBuffer().memoryAddress());
          assertEquals(
              expected[5], ((BigIntVector) id.getChild("table")).getDataBuffer().memoryAddress());
        }
        assertEquals(2, batch);
      }
    }
    assertEquals(0, memory.status().exportCopiedBytes());
  }

  @Test
  void aDeniedBitmapFailsTheBatchRequestWithTheManagedMemoryError() throws IOException {
    List<ResultBatch> batches = batches(List.of(mixed(10_000, 1)));
    long held = holder.governor().outstandingBytes();
    // The export's own bytes come from a holder too small for the packed Boolean bitmap.
    MemoryManager tight = new MemoryManager(1L << 30, 64, Duration.ofSeconds(1));
    ResultHolder small = holder(tight, 64);
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    ResultStreamReader reader =
        ArrowExport.resultStream(
            MIXED_NAMES, complete(MIXED_TYPES), left::pollFirst, () -> {}, small, tight);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(reader, stream);
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        IOException failure = assertThrows(IOException.class, imported::loadNextBatch);
        // Arrow Java's importer wraps the get_last_error text, which starts with the diagnostic.
        assertTrue(
            failure.getMessage().contains("message=LBJ-processor-memory-limit"),
            failure.getMessage());
      }
    }
    assertTrue(held > 0);
    // Change 135.20: the retains marked their slices closed; the bytes return with the region.
    assertEquals(
        0, holder.governor().resultRegion().openMemberBytes(), "the failed batch's retains closed");
    holder.release();
    assertEquals(0, holder.governor().outstandingBytes(), "the region returned the bytes");
    small.release();
    assertTrue(small.isClosed());
    assertEquals(List.of(), tight.close());
  }

  // Allocation

  /**
   * The heap bytes one steady-state batch may allocate per column: the publication records, the
   * views and their Arrow allocation managers and reference managers, the field node, and the
   * column's share of the record batch and of Arrow's load bookkeeping.
   */
  private static final long BATCH_BYTES_PER_COLUMN = 2 * 1024;

  /** The difference allowed between batch sizes: JIT and TLAB noise, independent of rows. */
  private static final long BATCH_BYTES_TOLERANCE = 512;

  private static final List<String> FIXED_NAMES = List.of("i64", "i32", "date", "text", "id");
  private static final List<LogicalTypeId> FIXED_TYPES =
      List.of(
          LogicalTypeId.INT64,
          LogicalTypeId.INT32,
          LogicalTypeId.DATE,
          LogicalTypeId.STRING,
          LogicalTypeId.INTERNAL_ID);

  @Tag("allocation")
  @Test
  void aBatchAllocatesAConstantPerColumnIndependentOfItsRowsAndNoNativeMemory() throws IOException {
    long small = heapBytesPerBatch(1_024, 64);
    long large = heapBytesPerBatch(16_384, 16);
    String measured = "1,024 rows: " + small + " B/batch, 16,384 rows: " + large + " B/batch";
    assertTrue(Math.abs(small - large) <= BATCH_BYTES_TOLERANCE, measured);
    assertTrue(small <= BATCH_BYTES_PER_COLUMN * FIXED_TYPES.size(), measured);
    assertTrue(large <= BATCH_BYTES_PER_COLUMN * FIXED_TYPES.size(), measured);
  }

  /** The median heap bytes of {@code count} batches of {@code rows}, after a warm-up. */
  private long heapBytesPerBatch(int rows, int count) throws IOException {
    List<List<Object[]>> values = new ArrayList<>();
    for (int b = 0; b < count; b++) {
      List<Object[]> all = mixed(rows, b);
      values.add(List.of(all.get(0), all.get(1), all.get(2), all.get(4), all.get(5)));
    }
    List<ResultBatch> batches = ResultBatches.of(FIXED_NAMES, FIXED_TYPES, values, holder);
    ResultStreamReader reader = stream(FIXED_NAMES, FIXED_TYPES, batches);
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long thread = Thread.currentThread().threadId();
    long[] perBatch = new long[count];
    MemoryMetrics metrics = holder.governor().metrics();
    long owners = 0;
    try {
      for (int b = 0; b < count; b++) {
        long before = threads.getThreadAllocatedBytes(thread);
        assertTrue(reader.loadNextBatch());
        perBatch[b] = threads.getThreadAllocatedBytes(thread) - before;
        if (b == 0) {
          // The first batch allocates the export's shared internal-ID child bitmap.
          owners = metrics.snapshot().ownersAllocated();
        } else {
          assertEquals(owners, metrics.snapshot().ownersAllocated(), "no native allocation");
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

  @Test
  void validCountsAWordAtATime() {
    try (var arena = java.lang.foreign.Arena.ofConfined()) {
      var bits = arena.allocate(24);
      bits.set(java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, 0, -1L);
      bits.set(java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, 8, 0b1011L);
      assertEquals(64, ResultStreamReader.validCount(bits, 64));
      assertEquals(67, ResultStreamReader.validCount(bits, 70));
    }
  }
}
