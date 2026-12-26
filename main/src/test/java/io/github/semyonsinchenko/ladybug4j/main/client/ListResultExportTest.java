package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Query-produced LIST and ARRAY results exported through {@link ArrowExport#exportStream}: the
 * committed native {@code scan-list-db} columns and expression-built lists import as Arrow {@code
 * +l} and {@code +w:<size>} columns with their nested UTF8 and Boolean children, every value equal
 * to the native capture, no list-specific export copy, and every client result released at the end.
 */
@Timeout(120)
class ListResultExportTest {

  private static final Path LIST_DB = NativeFixtures.path("node-scan/scan-list-db/scan-list-db");
  private static final Path EXPECTED =
      NativeFixtures.path("node-scan/scan-list-db/expected-values.json");

  private BufferAllocator consumer;
  private long exportAllocatorBaseline;
  private Database database;

  @BeforeEach
  void open() {
    consumer = new RootAllocator();
    exportAllocatorBaseline = ArrowCData.liveBlockBytes();
    database = Database.open(LIST_DB, TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)));
  }

  @AfterEach
  void everythingReleased() {
    database.close();
    consumer.close();
    assertEquals(exportAllocatorBaseline, ArrowCData.liveBlockBytes());
  }

  private record Exported(List<Field> fields, Map<Long, List<Object>> rows, long copied) {}

  /** Exports {@code query}, whose first column is the row id, and reads every row by that id. */
  private Exported export(String query) throws IOException {
    MemoryStatus before = database.memoryStatus();
    Map<Long, List<Object>> rows = new TreeMap<>();
    List<Field> fields;
    try (Connection connection = database.connect();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      QueryResult result = connection.query(query);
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
    assertEquals(0, ArrowExport.liveExportCount());
    assertEquals(0, database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
    return new Exported(fields, rows, after.exportCopiedBytes() - before.exportCopiedBytes());
  }

  /**
   * An imported Arrow value as plain Java: lists element-wise, UTF8 as strings. Read directly from
   * the vectors, because Arrow Java's own list {@code getObject} needs Jackson.
   */
  private static Object plain(FieldVector vector, int row) {
    if (vector.isNull(row)) {
      return null;
    }
    return switch (vector) {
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
      case LargeVarCharVector text -> new String(text.get(row), StandardCharsets.UTF_8);
      case VarCharVector text -> new String(text.get(row), StandardCharsets.UTF_8);
      case BitVector bits -> bits.get(row) == 1;
      case BigIntVector longs -> longs.get(row);
      default -> throw new IllegalStateException("unexpected vector " + vector);
    };
  }

  private static String format(ArrowType type) {
    return switch (type) {
      case ArrowType.List _ -> "+l";
      case ArrowType.FixedSizeList fixed -> "+w:" + fixed.getListSize();
      case ArrowType.LargeUtf8 _ -> "U";
      case ArrowType.Utf8 _ -> "u";
      case ArrowType.Bool _ -> "b";
      case ArrowType.Int integer -> (integer.getBitWidth() == 64 ? "l" : "i");
      default -> type.toString();
    };
  }

  private static String formats(Field field) {
    StringBuilder text = new StringBuilder(format(field.getType()));
    for (Field child : field.getChildren()) {
      text.append('<').append(formats(child)).append('>');
    }
    return text.toString();
  }

  @Test
  void nativeListAndArrayColumnsExportAsTheirCapturedValues() throws IOException {
    Exported exported =
        export("MATCH (n:L) RETURN n.id, n.li, n.ls, n.lb, n.lll, n.a2, n.as2, n.la, n.al");
    assertEquals(
        List.of(
            "l",
            "+l<l>",
            "+l<u>",
            "+l<b>",
            "+l<+l<l>>",
            "+w:2<l>",
            "+w:2<u>",
            "+l<+w:2<l>>",
            "+w:2<+l<l>>"),
        exported.fields().stream().map(ListResultExportTest::formats).toList());
    Map<?, ?> expected = (Map<?, ?>) BinderFixtures.MiniJson.parse(EXPECTED);
    List<?> columns = (List<?>) expected.get("columns");
    List<?> rows = (List<?>) expected.get("rows");
    List<String> selected = List.of("id", "li", "ls", "lb", "lll", "a2", "as2", "la", "al");
    assertEquals(rows.size(), exported.rows().size());
    for (Object captured : rows) {
      List<?> row = (List<?>) captured;
      long id = (Long) row.getFirst();
      List<Object> actual = exported.rows().get(id);
      for (int c = 0; c < selected.size(); c++) {
        Object want = row.get(columns.indexOf(selected.get(c)));
        assertEquals(want, actual.get(c), "id " + id + " column " + selected.get(c));
      }
    }
    assertEquals(0, exported.copied(), "list columns export without a copy");
  }

  @Test
  void expressionListsExportWithSlicedChildrenAndValidityTails() throws IOException {
    Exported exported =
        export(
            "MATCH (n:L) WHERE n.id < 70 RETURN n.id, list_slice(n.ls, 2, 3), "
                + "[n.id > 5, NULL], array_value(n.id, n.id), list_reverse(n.lb)");
    assertEquals(
        List.of("l", "+l<u>", "+l<b>", "+w:2<l>", "+l<b>"),
        exported.fields().stream().map(ListResultExportTest::formats).toList());
    assertEquals(70, exported.rows().size());
    for (Map.Entry<Long, List<Object>> row : exported.rows().entrySet()) {
      long id = row.getKey();
      List<Object> values = row.getValue();
      assertEquals(Arrays.asList(id > 5, null), values.get(2), "id " + id);
      assertEquals(List.of(id, id), values.get(3), "id " + id);
    }
    assertEquals(0, exported.copied(), "list columns export without a copy");
  }
}
