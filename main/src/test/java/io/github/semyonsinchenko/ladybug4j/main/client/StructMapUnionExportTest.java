package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.DenseUnionVector;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.MapVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Query-produced STRUCT, MAP and UNION results exported through {@link ArrowExport#exportStream}:
 * the committed native {@code scan-struct-db} columns and expression-built values import as Arrow
 * {@code +s}, {@code +m} and {@code +ud} columns with complete children, every value equal to the
 * native capture, no nested conversion copy, each union row's stored tag as its type ID, and a map
 * with a null key failing its batch with native's text while earlier batches stay valid and every
 * client result is released.
 */
@Timeout(120)
class StructMapUnionExportTest {

  private static final Path STRUCT_DB =
      NativeFixtures.path("node-scan/scan-struct-db/scan-struct-db");
  private static final Path EXPECTED =
      NativeFixtures.path("node-scan/scan-struct-db/expected-values.json");

  private BufferAllocator consumer;
  private long exportAllocatorBaseline;
  private Database database;

  @BeforeEach
  void open() {
    consumer = new RootAllocator();
    exportAllocatorBaseline = ArrowCData.liveBlockBytes();
    DatabaseOptions options = TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20));
    // One morsel per worker: two workers stream the small fixture in several batches.
    database =
        Database.open(STRUCT_DB, options.withExecution(options.execution().withRowsPerWorker(1)));
  }

  @AfterEach
  void everythingReleased() throws InterruptedException {
    assertEquals(0, ArrowExport.liveExportCount());
    // A released stream cancels its query without waiting; its untaken batches go shortly after.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes() != 0
        && System.nanoTime() < deadline) {
      Thread.sleep(1);
    }
    assertEquals(0, database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
    database.close();
    consumer.close();
    assertEquals(exportAllocatorBaseline, ArrowCData.liveBlockBytes());
  }

  private record Exported(
      List<Field> fields, List<LogicalType> types, Map<Long, List<Object>> rows, long copied) {}

  /** Exports {@code query}, whose first column is the row id, and reads every row by that id. */
  private Exported export(String query) throws IOException {
    MemoryStatus before = database.memoryStatus();
    Map<Long, List<Object>> rows = new TreeMap<>();
    List<Field> fields;
    List<LogicalType> types = new ArrayList<>();
    try (Connection connection = database.connect();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      QueryResult result = connection.query(query);
      for (int c = 0; c < result.columnCount(); c++) {
        types.add(result.columnLogicalType(c));
      }
      ArrowExport.exportStream(result, database, stream.memoryAddress());
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        fields = root.getSchema().getFields();
        while (reader.loadNextBatch()) {
          for (int row = 0; row < root.getRowCount(); row++) {
            List<Object> values = new ArrayList<>();
            for (FieldVector vector : root.getFieldVectors()) {
              values.add(plain(vector, row));
            }
            rows.put(((BigIntVector) root.getVector(0)).get(row), values);
          }
        }
      }
    }
    MemoryStatus after = database.memoryStatus();
    return new Exported(
        fields, types, rows, after.exportCopiedBytes() - before.exportCopiedBytes());
  }

  /**
   * An imported Arrow value in the capture's JSON form: a struct as its field list, a map as its
   * {@code [key, value]} pairs, a union as {@code {tag: member name, value}}, a list element-wise.
   * Read directly from the vectors, because Arrow Java's {@code getObject} needs Jackson.
   */
  private static Object plain(FieldVector vector, int row) {
    if (vector instanceof DenseUnionVector union) {
      int tag = union.getTypeId(row);
      FieldVector member = (FieldVector) union.getVectorByType((byte) tag);
      Map<String, Object> value = new LinkedHashMap<>();
      value.put("tag", member.getName());
      value.put("value", plain(member, union.getOffset(row)));
      return value;
    }
    if (vector.isNull(row)) {
      return null;
    }
    return switch (vector) {
      case MapVector map -> {
        StructVector entries = (StructVector) map.getDataVector();
        List<Object> out = new ArrayList<>();
        for (int i = map.getElementStartIndex(row); i < map.getElementEndIndex(row); i++) {
          out.add(
              Arrays.asList(
                  plain(entries.getChildrenFromFields().get(0), i),
                  plain(entries.getChildrenFromFields().get(1), i)));
        }
        yield out;
      }
      case ListVector list -> {
        List<Object> out = new ArrayList<>();
        for (int i = list.getElementStartIndex(row); i < list.getElementEndIndex(row); i++) {
          out.add(plain(list.getDataVector(), i));
        }
        yield out;
      }
      case FixedSizeListVector array -> {
        List<Object> out = new ArrayList<>();
        int start = row * array.getListSize();
        for (int i = start; i < start + array.getListSize(); i++) {
          out.add(plain(array.getDataVector(), i));
        }
        yield out;
      }
      case StructVector struct -> {
        List<Object> out = new ArrayList<>();
        for (FieldVector child : struct.getChildrenFromFields()) {
          out.add(plain(child, row));
        }
        yield out;
      }
      case LargeVarCharVector text -> new String(text.get(row), StandardCharsets.UTF_8);
      case VarCharVector text -> new String(text.get(row), StandardCharsets.UTF_8);
      case BitVector bits -> bits.get(row) == 1;
      case BigIntVector longs -> longs.get(row);
      default -> throw new IllegalStateException("unexpected vector " + vector);
    };
  }

  private static String format(ArrowType type) {
    return switch (type) {
      case ArrowType.Map _ -> "+m";
      case ArrowType.List _ -> "+l";
      case ArrowType.FixedSizeList fixed -> "+w:" + fixed.getListSize();
      case ArrowType.Struct _ -> "+s";
      case ArrowType.Union union -> "+ud:" + Arrays.toString(union.getTypeIds());
      case ArrowType.LargeUtf8 _ -> "U";
      case ArrowType.Utf8 _ -> "u";
      case ArrowType.Bool _ -> "b";
      case ArrowType.Int integer -> (integer.getBitWidth() == 64 ? "l" : "i");
      default -> type.toString();
    };
  }

  /** A field's format with its children, names, and nullability, in preorder. */
  private static String formats(Field field) {
    StringBuilder text =
        new StringBuilder(field.getName())
            .append(':')
            .append(format(field.getType()))
            .append(field.isNullable() ? "" : "!");
    for (Field child : field.getChildren()) {
      text.append('<').append(formats(child)).append('>');
    }
    return text.toString();
  }

  @Test
  void nativeStructMapAndUnionColumnsExportAsTheirCapturedValues() throws IOException {
    List<String> selected = List.of("id", "st", "ns", "los", "aos", "mpl", "u", "u2", "strs", "u3");
    Exported exported = export("MATCH (s:S) RETURN s." + String.join(", s.", selected));
    assertEquals(
        List.of(
            "s.id:l",
            "s.st:+s<a:l><b:u><c:+l<l:l>>",
            "s.ns:+s<x:+s<y:l><z:u>><arr:+w:2<l:l>><l:+l<l:l>>",
            "s.los:+l<l:+s<k:l><v:u>>",
            "s.aos:+w:2<l:+s<k:l><v:u>>",
            "s.mpl:+m<entries:+s!<KEY:l!><VALUE:+l<l:u>>>",
            "s.u:+ud:[0, 1]<x:l><y:u>",
            "s.u2:+ud:[0, 1]<a:l><b:l>",
            "s.strs:+s<s1:u><s2:u><s3:u>",
            "s.u3:+ud:[0, 1, 2]<a:l><b:l><c:l>"),
        exported.fields().stream().map(StructMapUnionExportTest::formats).toList());
    Map<?, ?> expected = (Map<?, ?>) BinderFixtures.MiniJson.parse(EXPECTED);
    List<?> columns = (List<?>) expected.get("columns");
    List<?> rows = (List<?>) expected.get("rows");
    assertEquals(rows.size(), exported.rows().size());
    for (Object captured : rows) {
      List<?> row = (List<?>) captured;
      long id = (Long) row.getFirst();
      List<Object> actual = exported.rows().get(id);
      for (int c = 0; c < selected.size(); c++) {
        Object want = row.get(columns.indexOf(selected.get(c)));
        Object got = actual.get(c);
        if (want == null && got instanceof Map<?, ?> union) {
          // A null union exports as type 0 over a null member-zero value, without validity.
          assertEquals(null, union.get("value"), "id " + id + " column " + selected.get(c));
          continue;
        }
        assertEquals(want, got, "id " + id + " column " + selected.get(c));
      }
    }
    assertEquals(0, exported.copied(), "nested columns export without a copy");
    // Public metadata carries the complete types.
    assertEquals("STRUCT(a INT64, b STRING, c INT64[])", exported.types().get(1).toString());
    assertEquals("MAP(INT64, STRING[])", exported.types().get(5).toString());
    assertEquals("UNION(a INT64, b INT64)", exported.types().get(7).toString());
  }

  @Test
  void aSameTypedUnionExportsItsStoredTag() throws IOException {
    // Row 0 stores member b of UNION(a INT64, b INT64); native v0.22.1 exports type ID 0 for it
    // because it picks the first member of the value's type. This recorded divergence keeps 1.
    Exported exported = export("MATCH (s:S) WHERE s.id = 0 RETURN s.id, s.u2");
    Map<String, Object> want = new LinkedHashMap<>();
    want.put("tag", "b");
    want.put("value", 0L);
    assertEquals(
        want,
        exported.rows().get(0L).get(1),
        "recorded divergence: native v0.22.1 exports Arrow type ID 0 (member a) for this row");
  }

  @Test
  void expressionValuesExportAsStructMapAndUnion() throws IOException {
    Exported exported =
        export(
            "MATCH (s:S) WHERE s.id = 0 RETURN s.id, {a: 1, b: 'x'} AS s, map(['k'], [1]) AS m,"
                + " union_value(n := 2) AS u");
    assertEquals(
        List.of("s.id:l", "s:+s<a:l><b:u>", "m:+m<entries:+s!<KEY:u!><VALUE:l>>", "u:+ud:[0]<n:l>"),
        exported.fields().stream().map(StructMapUnionExportTest::formats).toList());
    Map<String, Object> union = new LinkedHashMap<>();
    union.put("tag", "n");
    union.put("value", 2L);
    assertEquals(
        List.of(0L, List.of(1L, "x"), List.of(List.of("k", 1L)), union), exported.rows().get(0L));
    assertEquals(0, exported.copied(), "nested columns export without a copy");
  }

  @Test
  void aNullMapKeyFailsItsBatchWithNativeTextAndLeaksNothing() throws IOException {
    try (Connection connection = database.connect();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      QueryResult result = connection.query("RETURN map([1, NULL], [2, 3])");
      ArrowExport.exportStream(result, database, stream.memoryAddress());
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        IOException failure = assertThrows(IOException.class, reader::loadNextBatch);
        assertTrue(
            failure
                .getMessage()
                .contains(
                    ClientErrorCodes.ARROW_CONVERSION
                        + ": Cannot convert map with null key to Arrow: {1=2, =3}"),
            failure.getMessage());
      }
    }
  }

  @Test
  void batchesBeforeANullMapKeyStayValid() throws IOException {
    // The key is the row id below 2048 and null from there on, so the first batch exports and a
    // later one fails.
    String key = "list_concat([s.id], list_transform(range(2048, s.id), x -> [x, NULL][2]))[-1]";
    List<Long> received = new ArrayList<>();
    try (Connection connection = database.connect();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      QueryResult result =
          connection.query("MATCH (s:S) RETURN s.id, map([" + key + "], [s.id]) AS m");
      ArrowExport.exportStream(result, database, stream.memoryAddress());
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        IOException failure = null;
        while (failure == null) {
          try {
            if (!reader.loadNextBatch()) {
              break;
            }
          } catch (IOException e) {
            failure = e;
            break;
          }
          for (int row = 0; row < root.getRowCount(); row++) {
            long id = ((BigIntVector) root.getVector(0)).get(row);
            assertEquals(List.of(List.of(id, id)), plain(root.getVector(1), row), "id " + id);
            received.add(id);
          }
        }
        assertTrue(failure != null, "a later batch holds a null key");
        assertTrue(
            failure.getMessage().contains("Cannot convert map with null key to Arrow: {="),
            failure.getMessage());
      }
    }
    assertTrue(!received.isEmpty(), "the first batch was handed out");
    assertTrue(received.stream().allMatch(id -> id < 2048), received.toString());
  }
}
