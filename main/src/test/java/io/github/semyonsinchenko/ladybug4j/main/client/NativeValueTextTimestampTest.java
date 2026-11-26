package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Change 124, node-scan delta "Timestamps match native output", text part: every stored value of
 * the native fixture {@code temporal-db} renders through {@link NativeValueText} as native's {@code
 * lbug_value_to_string} printed it. The fixture's {@code api-captures.json} holds {@code [raw,
 * text]} cells for {@code X}, {@code K} and the ORDER BY captures; the full {@code N} and {@code R}
 * projections are captured as the SHA-256 of their JSON rows, so those rows are rebuilt from {@code
 * expected-values.json} with the rendered text and compared by digest.
 */
class NativeValueTextTimestampTest {

  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 30, new MemoryMetrics());

  private static Map<String, Object> tables;
  private static Map<String, Object> captures;

  @BeforeAll
  @SuppressWarnings("unchecked")
  static void readFixture() {
    Path root = NativeFixtures.path("node-scan/temporal-db");
    tables =
        (Map<String, Object>)
            ((Map<String, Object>)
                    BinderFixtures.MiniJson.parse(root.resolve("expected-values.json")))
                .get("tables");
    captures =
        (Map<String, Object>)
            ((Map<String, Object>) BinderFixtures.MiniJson.parse(root.resolve("api-captures.json")))
                .get("results");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> capture(String label) {
    return (Map<String, Object>) captures.get(label);
  }

  /** The native text of each of {@code values} (null for SQL NULL) in a vector of {@code type}. */
  private static List<String> render(LogicalTypeId type, List<Long> values) {
    List<String> out = new ArrayList<>();
    try (MemoryScope scope = MemoryScope.create("timestamp-text", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(values.size(), GOVERNOR, scope);
      try (ValueVector vector =
          ValueVector.allocate(
              VectorLayout.fixedWidth(Long.BYTES, true), values.size(), state, GOVERNOR, scope)) {
        for (int row = 0; row < values.size(); row++) {
          if (values.get(row) == null) {
            vector.setNull(row);
          } else {
            vector.setLong(row, values.get(row));
          }
        }
        vector.setBaseAndCount(0, values.size());
        for (int row = 0; row < values.size(); row++) {
          out.add(
              values.get(row) == null
                  ? null
                  : NativeValueText.render(vector.view(), row, LogicalType.of(type)));
        }
      } finally {
        state.close();
      }
    }
    return out;
  }

  /**
   * Checks every captured {@code [raw, text]} cell of {@code label}: its raw value renders as its
   * text in the capture's column type. Returns the number of cells checked.
   */
  @SuppressWarnings("unchecked")
  private static int checkCells(String label) {
    Map<String, Object> result = capture(label);
    List<Object> types = (List<Object>) result.get("types");
    int checked = 0;
    for (int c = 0; c < types.size(); c++) {
      LogicalTypeId type = LogicalTypeId.valueOf((String) types.get(c));
      if (!type.name().startsWith("TIMESTAMP")) {
        continue;
      }
      List<Long> raws = new ArrayList<>();
      List<String> texts = new ArrayList<>();
      for (Object row : (List<Object>) result.get("rows")) {
        List<Object> cell = (List<Object>) ((List<Object>) row).get(c);
        raws.add(cell == null ? null : ((Number) cell.get(0)).longValue());
        texts.add(cell == null ? null : (String) cell.get(1));
      }
      assertEquals(texts, render(type, raws), label + " column " + c);
      checked += raws.size();
    }
    return checked;
  }

  @Test
  void capturedCellsRenderAsNativeText() {
    int checked = 0;
    for (String label : captures.keySet()) {
      if (!capture(label).containsKey("rows")) {
        continue;
      }
      checked += checkCells(label);
    }
    // X (8 rows by 5 types), ten ORDER BY captures of 8 rows, K's 5 keys and its filtered key.
    assertEquals(8 * 5 + 10 * 8 + 5 + 1, checked);
  }

  @Test
  void theExtremesPrintNativesWrappedText() {
    assertEquals(
        Arrays.asList("1969-12-31 23:59:59", "1969-12-31 23:59:59.999", "1970-01-01 00:00:00"),
        List.of(
            render(LogicalTypeId.TIMESTAMP_SEC, List.of(Long.MAX_VALUE)).getFirst(),
            render(LogicalTypeId.TIMESTAMP_MS, List.of(Long.MAX_VALUE)).getFirst(),
            render(LogicalTypeId.TIMESTAMP_SEC, List.of(Long.MIN_VALUE)).getFirst()));
    assertEquals(
        List.of("0001-01-01 (BC) 00:00:00", "1970-01-01 00:00:00.000001"),
        List.of(
            render(LogicalTypeId.TIMESTAMP, List.of(-62_167_219_200_000_000L)).getFirst(),
            render(LogicalTypeId.TIMESTAMP_NS, List.of(1500L)).getFirst()));
  }

  @Test
  void theFullNodeProjectionMatchesNativesDigest() {
    assertEquals(
        capture("full-projection-N").get("rowsSha256"), digest(rows("N", 1), "full-projection-N"));
  }

  @Test
  void theRelationshipProjectionMatchesNativesDigest() {
    assertEquals(
        capture("rel-projection-R").get("rowsSha256"), digest(rows("R", 2), "rel-projection-R"));
  }

  /**
   * The rows of table {@code table} as native's capture holds them: the first {@code keys} INT64
   * columns as decimal text, then each timestamp as {@code [raw, text]}, sorted by the keys.
   */
  @SuppressWarnings("unchecked")
  private static List<List<Object>> rows(String table, int keys) {
    Map<String, Object> document = (Map<String, Object>) tables.get(table);
    List<Object> columns = (List<Object>) document.get("columns");
    List<List<Object>> stored = new ArrayList<>();
    for (Object row : (List<Object>) document.get("rows")) {
      stored.add((List<Object>) row);
    }
    stored.sort(
        (left, right) -> {
          for (int k = 0; k < keys; k++) {
            int compared =
                Long.compare(
                    ((Number) left.get(k)).longValue(), ((Number) right.get(k)).longValue());
            if (compared != 0) {
              return compared;
            }
          }
          return 0;
        });
    List<List<String>> texts = new ArrayList<>();
    for (int c = keys; c < columns.size(); c++) {
      LogicalTypeId type = LogicalTypeId.valueOf((String) ((List<Object>) columns.get(c)).get(1));
      List<Long> raws = new ArrayList<>();
      for (List<Object> row : stored) {
        raws.add(row.get(c) == null ? null : ((Number) row.get(c)).longValue());
      }
      texts.add(render(type, raws));
    }
    List<List<Object>> out = new ArrayList<>();
    for (int r = 0; r < stored.size(); r++) {
      List<Object> row = new ArrayList<>();
      for (int k = 0; k < keys; k++) {
        row.add(Long.toString(((Number) stored.get(r).get(k)).longValue()));
      }
      for (int c = keys; c < columns.size(); c++) {
        Object raw = stored.get(r).get(c);
        row.add(raw == null ? null : List.of(raw, texts.get(c - keys).get(r)));
      }
      out.add(row);
    }
    return out;
  }

  /** The SHA-256 of {@code rows} as Python's {@code json.dumps(rows, separators=(",", ":"))}. */
  private static String digest(List<List<Object>> rows, String label) {
    StringBuilder json = new StringBuilder();
    appendJson(json, rows);
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256")
              .digest(json.toString().getBytes(StandardCharsets.US_ASCII));
      return HexFormat.of().formatHex(hash);
    } catch (NoSuchAlgorithmException missing) {
      throw new AssertionError(label, missing);
    }
  }

  private static void appendJson(StringBuilder out, Object value) {
    switch (value) {
      case null -> out.append("null");
      case String text -> {
        assertTrue(text.chars().allMatch(ch -> ch >= 0x20 && ch < 0x7F && ch != '"' && ch != '\\'));
        out.append('"').append(text).append('"');
      }
      case Number number -> out.append(number.longValue());
      case List<?> list -> {
        out.append('[');
        for (int i = 0; i < list.size(); i++) {
          if (i > 0) {
            out.append(',');
          }
          appendJson(out, list.get(i));
        }
        out.append(']');
      }
      default -> throw new AssertionError("no JSON form of " + value);
    }
  }
}
