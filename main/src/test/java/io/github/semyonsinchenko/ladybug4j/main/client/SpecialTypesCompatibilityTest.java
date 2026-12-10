package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.function.string.BlobUuidText;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 158: every query of {@code special-types-db}'s {@code api-captures.json} runs here, and
 * each cell renders as the text native's {@code lbug_value_to_string} printed. The captures cover
 * BLOB, UUID and JSON at the top level, in lists and structs, and as relationship properties;
 * ordering by UUID and BLOB; casts to STRING; {@code octet_length}; and grouping by JSON.
 */
@Timeout(120)
class SpecialTypesCompatibilityTest {

  private static final Path FIXTURE = NativeFixtures.path("node-scan/special-types-db");

  @SuppressWarnings("unchecked")
  private static Map<String, Object> captures() {
    Map<String, Object> captures =
        (Map<String, Object>) BinderFixtures.MiniJson.parse(FIXTURE.resolve("api-captures.json"));
    return captures;
  }

  private static List<List<String>> run(Connection connection, String query) {
    List<List<String>> rows = new ArrayList<>();
    try (QueryResult result = connection.query(query)) {
      ResultBatch batch;
      while ((batch = result.next()) != null) {
        try (ResultBatch current = batch) {
          for (int row = 0; row < current.rowCount(); row++) {
            List<String> cells = new ArrayList<>();
            for (int column = 0; column < current.columnCount(); column++) {
              cells.add(current.isNull(row, column) ? null : text(current, row, column));
            }
            rows.add(cells);
          }
        }
      }
    }
    return rows;
  }

  /** A cell as native text: nested values through {@link NativeValueText}, scalars directly. */
  private static String text(ResultBatch batch, int row, int column) {
    return switch (batch.columnType(column)) {
      case LIST, ARRAY, STRUCT, MAP, UNION ->
          NativeValueText.render(batch.nestedView(column), row, batch.columnLogicalType(column));
      case INT64 -> Long.toString(batch.getLong(row, column));
      case BLOB -> {
        byte[] bytes = batch.getBytes(row, column);
        yield BlobUuidText.blobText(MemorySegment.ofArray(bytes), 0, bytes.length);
      }
      case UUID ->
          BlobUuidText.uuidText(batch.getInt128Low(row, column), batch.getInt128High(row, column));
      default -> batch.getString(row, column);
    };
  }

  @Test
  @SuppressWarnings("unchecked")
  void everyCapturedQueryRendersAsNativeText() {
    Map<String, Object> captures = captures();
    Map<String, Object> queries = (Map<String, Object>) captures.get("queries");
    Map<String, Object> results = (Map<String, Object>) captures.get("results");
    try (Database database =
            Database.open(FIXTURE.resolve("special-types-db"), DatabaseOptions.defaults());
        Connection connection = database.connect()) {
      for (Map.Entry<String, Object> query : queries.entrySet()) {
        List<Object> expected =
            (List<Object>) ((Map<String, Object>) results.get(query.getKey())).get("rows");
        List<List<String>> actual = run(connection, (String) query.getValue());
        assertEquals(expected.size(), actual.size(), query.getKey());
        for (int row = 0; row < actual.size(); row++) {
          assertEquals(expected.get(row), actual.get(row), query.getKey() + " row " + row);
        }
      }
    }
  }

  /** Row {@code row} of {@code expected-values.json} for table {@code N}. */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> recipe(int row) {
    Map<String, Object> values =
        (Map<String, Object>)
            BinderFixtures.MiniJson.parse(FIXTURE.resolve("expected-values.json"));
    Map<String, Object> table =
        (Map<String, Object>) ((Map<String, Object>) values.get("tables")).get("N");
    return (Map<String, Object>) ((List<Object>) table.get("rows")).get(row);
  }

  private static List<List<String>> run(
      Connection connection,
      String query,
      io.github.semyonsinchenko.ladybug4j.main.QueryParameters values) {
    List<List<String>> rows = new ArrayList<>();
    try (QueryResult result = connection.query(query, values)) {
      ResultBatch batch;
      while ((batch = result.next()) != null) {
        try (ResultBatch current = batch) {
          for (int row = 0; row < current.rowCount(); row++) {
            List<String> cells = new ArrayList<>();
            for (int column = 0; column < current.columnCount(); column++) {
              cells.add(current.isNull(row, column) ? null : text(current, row, column));
            }
            rows.add(cells);
          }
        }
      }
    }
    return rows;
  }

  /** UUID and BLOB parameters, and comparisons with constants, select the recipe's rows. */
  @Test
  void parametersAndConstantsSelectTheirRows() {
    Map<String, Object> row = recipe(10);
    String uuid = (String) row.get("u");
    byte[] blob = java.util.HexFormat.of().parseHex((String) row.get("b"));
    try (Database database =
            Database.open(FIXTURE.resolve("special-types-db"), DatabaseOptions.defaults());
        Connection connection = database.connect()) {
      assertEquals(
          List.of(List.of("10")),
          run(
              connection,
              "MATCH (n:N) WHERE n.u = $u AND n.b = $b RETURN n.id",
              io.github.semyonsinchenko.ladybug4j.main.QueryParameters.empty()
                  .withUuid("u", java.util.UUID.fromString(uuid))
                  .withBlob("b", blob)));
      assertEquals(
          List.of(List.of("10")),
          run(
              connection,
              "MATCH (n:N) WHERE n.u = UUID('" + uuid.toUpperCase() + "') RETURN n.id",
              io.github.semyonsinchenko.ladybug4j.main.QueryParameters.empty()));
      assertEquals(
          List.of(List.of(uuid, "36")),
          run(
              connection,
              "MATCH (n:N) WHERE n.id = 10 RETURN CAST(n.u AS STRING), size(CAST(n.u AS STRING))",
              io.github.semyonsinchenko.ladybug4j.main.QueryParameters.empty()));
    }
  }

  /**
   * The Arrow export of change 158: UUID as fixed-size binary 16 with {@code arrow.uuid} metadata
   * and canonical big-endian bytes (a counted copy), BLOB as large binary, JSON as large text.
   */
  @Test
  void arrowExportCarriesNativeFormats() throws java.io.IOException {
    try (Database database =
            Database.open(FIXTURE.resolve("special-types-db"), DatabaseOptions.defaults());
        ClientSession session = ClientSession.over(database)) {
      long before = database.memoryStatus().exportCopiedBytes();
      long parameters = session.createParameters();
      long handle =
          session.prepare(
              "MATCH (n:N) WHERE n.id < 6 RETURN n.id, n.u, n.b, n.j ORDER BY n.id", parameters);
      try (org.apache.arrow.memory.BufferAllocator allocator =
              new org.apache.arrow.memory.RootAllocator();
          org.apache.arrow.c.ArrowArrayStream stream =
              org.apache.arrow.c.ArrowArrayStream.allocateNew(allocator)) {
        session.run(handle);
        session.exportStream(handle, stream.memoryAddress());
        try (org.apache.arrow.vector.ipc.ArrowReader reader =
            org.apache.arrow.c.Data.importArrayStream(allocator, stream)) {
          org.apache.arrow.vector.VectorSchemaRoot root = reader.getVectorSchemaRoot();
          org.apache.arrow.vector.types.pojo.Field uuid = root.getSchema().getFields().get(1);
          assertEquals(
              new org.apache.arrow.vector.types.pojo.ArrowType.FixedSizeBinary(16), uuid.getType());
          assertEquals("arrow.uuid", uuid.getMetadata().get("ARROW:extension:name"));
          assertEquals(
              org.apache.arrow.vector.types.pojo.ArrowType.LargeBinary.INSTANCE,
              root.getSchema().getFields().get(2).getType());
          assertEquals(
              org.apache.arrow.vector.types.pojo.ArrowType.LargeUtf8.INSTANCE,
              root.getSchema().getFields().get(3).getType());
          int rows = 0;
          while (reader.loadNextBatch()) {
            org.apache.arrow.vector.FixedSizeBinaryVector uuids =
                (org.apache.arrow.vector.FixedSizeBinaryVector) root.getVector(1);
            org.apache.arrow.vector.LargeVarBinaryVector blobs =
                (org.apache.arrow.vector.LargeVarBinaryVector) root.getVector(2);
            for (int row = 0; row < root.getRowCount(); row++, rows++) {
              Map<String, Object> want = recipe(rows);
              Object u = want.get("u");
              assertEquals(u == null, uuids.isNull(row), "row " + rows);
              if (u != null) {
                assertEquals(
                    ((String) u).replace("-", ""),
                    java.util.HexFormat.of().formatHex(uuids.get(row)),
                    "row " + rows);
              }
              Object b = want.get("b");
              assertEquals(b == null, blobs.isNull(row), "row " + rows);
              if (b != null) {
                assertEquals(b, java.util.HexFormat.of().formatHex(blobs.get(row)), "row " + rows);
              }
            }
          }
          assertEquals(6, rows);
        }
      }
      // One 16-byte conversion per exported UUID slot, counted as a copy.
      assertEquals(6L * 16, database.memoryStatus().exportCopiedBytes() - before);
    }
  }
}
