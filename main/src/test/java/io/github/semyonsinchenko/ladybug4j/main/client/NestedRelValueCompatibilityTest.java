package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures.MiniJson;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Queries over the nested relationship properties of the native {@code nested-rel-db} (STRUCT,
 * fixed-size DOUBLE arrays up to 300 elements, lists, a map, a union and a nested struct) return,
 * row for row, the native {@code v0.22.1} shell text of the committed {@code -m csv} captures, in
 * both directions, with field and element extraction, at one worker and at four.
 */
@Timeout(300)
class NestedRelValueCompatibilityTest {

  private static final Path ROOT = NativeFixtures.path("csr-scan/nested-rel-db");

  @Test
  void everyCapturedQueryReturnsTheNativeShellTextAtOneAndFourWorkers() {
    List<?> captures =
        (List<?>) ((Map<?, ?>) MiniJson.parse(ROOT.resolve("queries.json"))).get("captures");
    assertEquals(5, captures.size());
    for (int threads : new int[] {1, 4}) {
      try (Database database =
              Database.open(
                  ROOT.resolve("nested-rel-db"),
                  TestDatabases.options(threads, 1L << 30, Duration.ofSeconds(60)));
          Connection connection = database.connect()) {
        for (Object entry : captures) {
          Map<?, ?> capture = (Map<?, ?>) entry;
          String statement = (String) capture.get("statement");
          String label = capture.get("label") + " x" + threads;
          List<List<String>> want = captured((String) capture.get("expectedRowsFile"));
          List<List<String>> actual =
              rows(connection, statement.substring(0, statement.length() - 1));
          assertEquals(want.size(), actual.size(), label);
          assertTrue(!want.isEmpty(), label);
          for (int i = 0; i < want.size(); i++) {
            assertEquals(want.get(i), actual.get(i), label + " row " + i);
          }
        }
      }
    }
  }

  /** The captured rows; the shell prints null and the empty string alike, as an empty field. */
  private static List<List<String>> captured(String file) {
    List<?> rows =
        (List<?>)
            ((Map<?, ?>) MiniJson.parse(NativeFixtures.path("csr-scan").resolve(file))).get("rows");
    List<List<String>> out = new ArrayList<>();
    for (Object row : rows) {
      List<String> values = new ArrayList<>();
      for (Object value : (List<?>) row) {
        values.add(value == null ? "" : value.toString());
      }
      out.add(values);
    }
    return out;
  }

  private static List<List<String>> rows(Connection connection, String query) {
    List<List<String>> out = new ArrayList<>();
    try (QueryResult result = connection.query(query)) {
      for (ResultBatch next = result.next(); next != null; next = result.next()) {
        try (ResultBatch batch = next) {
          for (int row = 0; row < batch.rowCount(); row++) {
            List<String> values = new ArrayList<>();
            for (int c = 0; c < batch.columnCount(); c++) {
              values.add(text(batch, row, c));
            }
            out.add(values);
          }
        }
      }
    }
    return out;
  }

  private static String text(ResultBatch batch, int row, int column) {
    if (batch.isNull(row, column)) {
      return "";
    }
    LogicalType type = batch.columnLogicalType(column);
    return switch (type.id()) {
      case LIST, ARRAY, STRUCT, MAP, UNION ->
          NativeValueText.render(batch.nestedView(column), row, type);
      case STRING -> batch.getString(row, column);
      case DOUBLE -> {
        StringBuilder out = new StringBuilder();
        NativeValueText.appendFixed(out, batch.getDouble(row, column));
        yield out.toString();
      }
      default -> String.valueOf(batch.getLong(row, column));
    };
  }
}
