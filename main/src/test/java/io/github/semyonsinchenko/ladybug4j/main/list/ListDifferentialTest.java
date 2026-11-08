package io.github.semyonsinchenko.ladybug4j.main.list;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Seeded differential test of the list functions, lambdas and quantifiers: random lists with null
 * parents, empty lists, and null elements, projected after filters that leave all, sparse, and
 * dense selections, against the independent row reference evaluator, which calls the same per-value
 * list definitions over one-row vectors with its own row, null, and loop handling. Values and first
 * errors must agree.
 */
@Timeout(300)
class ListDifferentialTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final int ROWS = 1500;

  private static final List<String> FILTERS =
      List.of("", "WHERE n.k > 2 ", "WHERE n.id > 5 AND n.k <> 0 ");

  private static final List<String> EXPRESSIONS =
      List.of(
          "n.l[n.k]",
          "list_slice(n.l, n.k, 2)",
          "n.k IN n.l",
          "list_position(n.l, n.k)",
          "list_concat(n.l, n.m)",
          "list_append(n.l, n.k)",
          "list_prepend(n.m, n.k)",
          "list_reverse(n.s)",
          "n.l = n.m",
          "n.l < n.m",
          "n.s >= ['b']",
          "size(n.s)",
          "[n.k, n.id, NULL]",
          "array_value(n.k, n.id)",
          "range(n.k, 3)",
          "list_contains(n.s, n.x)",
          "[[n.k], n.l][-1]",
          "list_transform(n.l, x -> x = n.k)",
          "list_filter(n.l, x -> x > n.k)",
          "list_filter(n.s, y -> list_contains(n.s, n.x))",
          "list_transform([n.l, n.m], z -> list_filter(z, w -> w <> n.k))",
          "list_transform(n.l, x -> [x, n.id][n.k])",
          // Two fallible body nodes failing at different elements and parents.
          "list_transform(n.l, x -> [10, 20][x] < [n.k][x])",
          "list_filter(n.l, x -> [x][n.k] > [1, 2, 3][x])",
          "list_transform(n.m, y -> list_transform([y, n.k], z -> [7][z] = [8, 9][y]))",
          // Change 114 quantifiers: per-parent counts with captured thresholds and errors.
          "all(x IN n.l WHERE x > n.k)",
          "any(x IN n.l WHERE x = n.k)",
          "none(y IN n.s WHERE y = n.x)",
          "single(x IN n.m WHERE x > 2)",
          "any(z IN [n.l, n.m] WHERE all(w IN z WHERE w <> n.k))",
          "single(x IN n.l WHERE [x][n.k] > 0)");

  private record Table(InMemoryTables tables, Map<String, List<Object>> columns) {}

  private static Table table(long seed) {
    Random random = new Random(seed);
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("l", LogicalTypeId.STRING),
                property("m", LogicalTypeId.STRING),
                property("k", LogicalTypeId.INT64),
                property("s", LogicalTypeId.STRING),
                property("x", LogicalTypeId.STRING))
            .build();
    LogicalType ints = LogicalType.list(LogicalType.INT64);
    catalog = InMemoryTables.withPropertyType(catalog, "T", "l", ints);
    catalog = InMemoryTables.withPropertyType(catalog, "T", "m", ints);
    catalog =
        InMemoryTables.withPropertyType(catalog, "T", "s", LogicalType.list(LogicalType.STRING));
    Map<String, List<Object>> columns = new HashMap<>();
    for (String name : List.of("id", "l", "m", "k", "s", "x")) {
      columns.put(name, new ArrayList<>());
    }
    for (int row = 0; row < ROWS; row++) {
      columns.get("id").add((long) row);
      columns.get("l").add(randomList(random, () -> (long) random.nextInt(6)));
      columns.get("m").add(randomList(random, () -> (long) random.nextInt(6)));
      columns.get("k").add(random.nextInt(12) == 0 ? null : (long) (random.nextInt(7) - 2));
      columns
          .get("s")
          .add(randomList(random, () -> String.valueOf((char) ('a' + random.nextInt(3)))));
      columns
          .get("x")
          .add(random.nextInt(9) == 0 ? null : String.valueOf((char) ('a' + random.nextInt(4))));
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    for (Map.Entry<String, List<Object>> column : columns.entrySet()) {
      builder.column("T", column.getKey(), column.getValue().toArray());
    }
    return new Table(builder.build(), columns);
  }

  private static List<Object> randomList(
      Random random, java.util.function.Supplier<Object> element) {
    if (random.nextInt(10) == 0) {
      return null;
    }
    int size = random.nextInt(4) == 0 ? random.nextInt(13) : random.nextInt(5);
    List<Object> list = new ArrayList<>(size);
    for (int i = 0; i < size; i++) {
      list.add(random.nextInt(8) == 0 ? null : element.get());
    }
    return list;
  }

  /** The reference form of a table value: strings as byte strings, lists element-wise. */
  private static Object reference(Object value) {
    return switch (value) {
      case null -> null;
      case String text -> RowReferenceEvaluator.of(text);
      case List<?> list -> {
        List<Object> out = new ArrayList<>();
        for (Object element : list) {
          out.add(reference(element));
        }
        yield out;
      }
      default -> value;
    };
  }

  /** An executed value in the reference form. */
  private static Object executed(Object value) {
    return switch (value) {
      case null -> null;
      case String text -> new RowReferenceEvaluator.Str(text.getBytes(StandardCharsets.UTF_8));
      case List<?> list -> {
        List<Object> out = new ArrayList<>();
        for (Object element : list) {
          out.add(executed(element));
        }
        yield out;
      }
      default -> value;
    };
  }

  private static void collectProperties(BoundExpression expression, Map<String, String> out) {
    if (expression instanceof BoundExpression.PropertyExpression property) {
      out.put(property.uniqueName(), property.propertyName());
    }
    for (BoundExpression child : expression.children()) {
      collectProperties(child, out);
    }
  }

  @Test
  void listFunctionsAgreeWithTheRowReferenceEvaluator() {
    int compared = 0;
    for (long seed : new long[] {10903, 10904, 10905}) {
      Table table = table(seed);
      try (InMemoryTables tables = table.tables()) {
        InMemoryStorage storage = InMemoryStorage.of(tables);
        for (String filter : FILTERS) {
          for (String expression : EXPRESSIONS) {
            String query = "MATCH (n:T) " + filter + "RETURN n.id, " + expression;
            compared += compare(storage, table.columns(), query);
          }
        }
      }
    }
    assertEquals(true, compared > 10_000, "compared " + compared + " values");
  }

  private static int compare(
      InMemoryStorage storage, Map<String, List<Object>> columns, String query) {
    BoundRegularQuery bound =
        (BoundRegularQuery)
            Binder.bind(
                BinderFixtures.parse(query),
                storage.catalog(),
                REGISTRY,
                TestConstants.evaluator());
    BoundExpression projected =
        bound
            .singleQueries()
            .getFirst()
            .queryParts()
            .getFirst()
            .projectionBody()
            .projectionExpressions()
            .get(1);
    Map<String, String> properties = new HashMap<>();
    collectProperties(projected, properties);
    // The rows the filter keeps, in id order, as the reference evaluator's inputs.
    List<Map<String, Object>> rows = new ArrayList<>();
    List<Long> ids = new ArrayList<>();
    for (int row = 0; row < ROWS; row++) {
      if (!keeps(query, columns, row)) {
        continue;
      }
      Map<String, Object> values = new HashMap<>();
      for (Map.Entry<String, String> property : properties.entrySet()) {
        values.put(property.getKey(), reference(columns.get(property.getValue()).get(row)));
      }
      rows.add(values);
      ids.add((long) row);
    }
    RowReferenceEvaluator.BatchOutcome oracle =
        RowReferenceEvaluator.evaluateBatch(projected, rows);
    if (oracle.failed()) {
      RuntimeException failure =
          assertThrows(
              RuntimeException.class,
              () -> InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), query),
              query);
      ExpressionEvaluationException evaluation = null;
      for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
        if (cause instanceof ExpressionEvaluationException found) {
          evaluation = found;
        }
      }
      if (evaluation == null) {
        throw new AssertionError(query + " failed without an evaluation error", failure);
      }
      assertEquals(oracle.failure().nativeMessage(), evaluation.nativeMessage(), query);
      // The in-memory scan keeps table order in one chunk, so a row's position is its id.
      assertEquals(ids.get(oracle.failedRow()).intValue(), evaluation.row(), query + ": row");
      assertEquals(
          oracle.failedNode().span().startOffset(),
          evaluation.source().startOffset(),
          query + ": failing node " + oracle.failedNode().render());
      return 1;
    }
    List<List<Object>> result =
        new ArrayList<>(InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), query));
    result.sort((a, b) -> Long.compare((Long) a.getFirst(), (Long) b.getFirst()));
    assertEquals(ids.size(), result.size(), query);
    for (int i = 0; i < result.size(); i++) {
      assertEquals(ids.get(i), result.get(i).getFirst(), query);
      assertEquals(
          oracle.values().get(i), executed(result.get(i).get(1)), query + " id " + ids.get(i));
    }
    return result.size();
  }

  /** The test's own evaluation of the three filters. */
  private static boolean keeps(String query, Map<String, List<Object>> columns, int row) {
    Long k = (Long) columns.get("k").get(row);
    if (query.contains("WHERE n.k > 2 ")) {
      return k != null && k > 2;
    }
    if (query.contains("WHERE n.id > 5 AND n.k <> 0 ")) {
      return row > 5 && k != null && k != 0;
    }
    return true;
  }
}
