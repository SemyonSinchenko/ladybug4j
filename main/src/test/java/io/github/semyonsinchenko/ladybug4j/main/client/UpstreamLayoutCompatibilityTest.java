package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures.MiniJson;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Two layouts native {@code v0.22.1} writes and the readers once rejected return native's values:
 * STRING dictionaries whose bytes are one repeated byte (a CONSTANT data body without pages; node
 * keys, values of several lengths, list leaves and a relationship property) and node groups whose
 * leading rows were deleted before a checkpoint (the first chunked group starts past row 0). Every
 * query of {@code node-scan/constant-dictionary-db} and {@code node-scan/deleted-prefix-db} returns
 * the liblbug capture's text at one worker and at four.
 */
@Timeout(300)
class UpstreamLayoutCompatibilityTest {

  private static final Path ROOT = NativeFixtures.path("node-scan");

  @Test
  void constantDictionaryQueriesReturnNativeValues() {
    Map<String, Long> metrics = runCaptures("constant-dictionary-db");
    // The distinct 'z' runs are nearly unique, so their predicates read the stored bytes; F's few
    // shared codes are evaluated once per dictionary entry. Both read the CONSTANT body.
    for (String label : List.of("runs-prefix", "runs-equals", "runs-contains")) {
      assertTrue(metrics.get(label + " in place") > 0, label + " never ran on the stored bytes");
    }
    assertTrue(metrics.get("code-equals dictionary") > 0, "code-equals skipped its entries");
  }

  @Test
  void deletedPrefixQueriesReturnNativeValues() {
    runCaptures("deleted-prefix-db");
  }

  /**
   * Runs every capture of {@code name} at one worker and at four and returns, per label, the
   * one-worker totals of the in-place and per-entry predicate metrics.
   */
  private static Map<String, Long> runCaptures(String name) {
    Map<?, ?> captures =
        (Map<?, ?>) MiniJson.parse(ROOT.resolve(name).resolve("api-captures.json"));
    Map<?, ?> queries = (Map<?, ?>) captures.get("queries");
    Map<?, ?> results = (Map<?, ?>) captures.get("results");
    Map<String, Long> metrics = new java.util.HashMap<>();
    for (int threads : new int[] {1, 4}) {
      try (Database database =
              Database.open(
                  ROOT.resolve(name).resolve(name),
                  TestDatabases.options(threads, 1L << 30, Duration.ofSeconds(60)));
          Connection connection = database.connect()) {
        for (Map.Entry<?, ?> query : queries.entrySet()) {
          String label = (String) query.getKey();
          List<List<String>> want = expected((Map<?, ?>) results.get(label));
          assertTrue(!want.isEmpty(), label);
          try (QueryResult result = connection.query((String) query.getValue())) {
            assertEquals(want, rows(result), label + " x" + threads);
            if (threads == 1) {
              QueryProfile profile = result.profile();
              metrics.put(
                  label + " in place",
                  profile.total(QueryProfile.Metric.PREDICATE_IN_PLACE_VALUES));
              metrics.put(
                  label + " dictionary",
                  profile.total(QueryProfile.Metric.PREDICATE_DICTIONARY_VALUES));
            }
          }
        }
      }
    }
    return metrics;
  }

  /** The captured rows: native value text, and null for a null. */
  private static List<List<String>> expected(Map<?, ?> result) {
    List<List<String>> out = new ArrayList<>();
    for (Object row : (List<?>) result.get("rows")) {
      List<String> values = new ArrayList<>();
      for (Object value : (List<?>) row) {
        values.add(value == null ? null : value.toString());
      }
      out.add(values);
    }
    return out;
  }

  private static List<List<String>> rows(QueryResult result) {
    List<List<String>> out = new ArrayList<>();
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
    return out;
  }

  private static String text(ResultBatch batch, int row, int column) {
    if (batch.isNull(row, column)) {
      return null;
    }
    LogicalType type = batch.columnLogicalType(column);
    return switch (type.id()) {
      case LIST -> NativeValueText.render(batch.nestedView(column), row, type);
      case STRING -> batch.getString(row, column);
      case INT128 -> batch.getBigInteger(row, column).toString();
      case INTERNAL_ID -> {
        InternalId id = batch.getInternalId(row, column);
        yield id.tableId() + ":" + id.offset();
      }
      default -> String.valueOf(batch.getLong(row, column));
    };
  }
}
