package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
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
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 114: a seeded differential test of the path functions, {@code properties}, element fields
 * and the quantifiers over executed path values. A random graph with cycles, parallel edges, null
 * properties and null list properties yields paths of length 0 to 3, projected after filters on the
 * destination that leave all, dense and sparse selections over batches with tails; each executed
 * function value equals the row reference evaluator's value over the same row's executed path,
 * which calls the same per-value definitions over one-row vectors.
 */
@Timeout(300)
class PathDifferentialTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final int NODES = 30;

  private static final List<String> FILTERS =
      List.of("", "WHERE b.k > 1 ", "WHERE b.k = 0 AND a.k <> 3 ");

  private static final List<String> EXPRESSIONS =
      List.of(
          "nodes(p)",
          "rels(p)",
          "size(nodes(p))",
          "properties(rels(p), 'w')",
          "properties(nodes(p), 'name')",
          "properties(nodes(p), 'tags')",
          "is_trail(p)",
          "is_acyclic(p)",
          "list_transform(rels(p), r -> r.w)",
          "list_transform(nodes(p), n -> n.tags)",
          "all(r IN rels(p) WHERE r.w > 2)",
          "any(n IN nodes(p) WHERE n.name = 'n3')",
          "none(r IN rels(p) WHERE r.note IS NOT NULL)",
          "single(n IN nodes(p) WHERE n.k = 0)");

  private static InMemoryTables graph(long seed) {
    Random random = new Random(seed);
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("k", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING),
                property("tags", LogicalTypeId.STRING))
            .rel(
                "R",
                "P",
                "P",
                property("w", LogicalTypeId.INT64),
                property("note", LogicalTypeId.STRING))
            .build();
    catalog =
        InMemoryTables.withPropertyType(catalog, "P", "tags", LogicalType.list(LogicalType.STRING));
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[NODES];
    Object[] ks = new Object[NODES];
    Object[] names = new Object[NODES];
    Object[] tags = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
      ks[i] = (long) random.nextInt(5);
      names[i] = random.nextInt(6) == 0 ? null : "n" + random.nextInt(8);
      tags[i] =
          random.nextInt(5) == 0
              ? null
              : random.nextInt(4) == 0
                  ? List.of()
                  : Arrays.asList("t" + random.nextInt(3), random.nextBoolean() ? null : "u");
    }
    builder.column("P", "id", ids).column("P", "k", ks).column("P", "name", names);
    builder.column("P", "tags", tags);
    for (int i = 0; i < NODES; i++) {
      int degree = random.nextInt(4);
      for (int d = 0; d < degree; d++) {
        // Near neighbours make cycles and repeated targets make parallel edges.
        int target = random.nextInt(3) == 0 ? i : (i + random.nextInt(5)) % NODES;
        builder.edge(
            "R",
            i,
            target,
            random.nextInt(5) == 0 ? null : (long) random.nextInt(6),
            random.nextInt(3) == 0 ? null : "e" + random.nextInt(4));
      }
    }
    return builder.build();
  }

  @Test
  void pathFunctionsAgreeWithTheRowReferenceEvaluator() {
    int compared = 0;
    for (long seed : new long[] {11401}) {
      try (InMemoryTables tables = graph(seed)) {
        InMemoryStorage storage = InMemoryStorage.of(tables);
        for (String filter : FILTERS) {
          for (String expression : EXPRESSIONS) {
            String query = "MATCH p = (a:P)-[:R*0..3]->(b:P) " + filter + "RETURN p, " + expression;
            compared += compare(storage, query);
          }
        }
      }
    }
    assertTrue(compared > 3_000, "compared " + compared + " values");
  }

  /** Compares every row of {@code query}; returns the number of rows. */
  private static int compare(InMemoryStorage storage, String query) {
    BoundRegularQuery bound =
        (BoundRegularQuery)
            Binder.bind(
                BinderFixtures.parse(query),
                storage.catalog(),
                REGISTRY,
                TestConstants.evaluator());
    List<BoundExpression> projections =
        bound
            .singleQueries()
            .getFirst()
            .queryParts()
            .getFirst()
            .projectionBody()
            .projectionExpressions();
    String path = projections.get(0).uniqueName();
    BoundExpression projected = projections.get(1);
    List<List<Object>> result =
        new ArrayList<>(InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), query));
    assertTrue(!result.isEmpty() || query.contains("b.k = 0"), query + " returned no rows");
    List<Map<String, Object>> rows = new ArrayList<>(result.size());
    for (List<Object> row : result) {
      Map<String, Object> values = new HashMap<>();
      values.put(path, reference(row.get(0)));
      rows.add(values);
    }
    RowReferenceEvaluator.BatchOutcome oracle =
        RowReferenceEvaluator.evaluateBatch(projected, rows);
    assertTrue(!oracle.failed(), query + ": the reference failed: " + oracle.failure());
    for (int i = 0; i < result.size(); i++) {
      assertEquals(
          plain(oracle.values().get(i)),
          plain(result.get(i).get(1)),
          query + " path " + result.get(i).get(0));
    }
    return result.size();
  }

  /** The reference form of an executed value: strings as byte strings, recursively. */
  private static Object reference(Object value) {
    return switch (value) {
      case null -> null;
      case String text -> RowReferenceEvaluator.of(text);
      case List<?> list -> {
        List<Object> out = new ArrayList<>(list.size());
        for (Object element : list) {
          out.add(reference(element));
        }
        yield out;
      }
      case NestedTestValues.Struct struct -> {
        List<Object> fields = new ArrayList<>(struct.fields().size());
        for (Object field : struct.fields()) {
          fields.add(reference(field));
        }
        yield new NestedTestValues.Struct(fields);
      }
      default -> value;
    };
  }

  /** A value with every byte string as text, recursively, so both forms compare equal. */
  private static Object plain(Object value) {
    return switch (value) {
      case null -> null;
      case RowReferenceEvaluator.Str text -> new String(text.bytes(), StandardCharsets.UTF_8);
      case List<?> list -> {
        List<Object> out = new ArrayList<>(list.size());
        for (Object element : list) {
          out.add(plain(element));
        }
        yield out;
      }
      case NestedTestValues.Struct struct -> {
        List<Object> fields = new ArrayList<>(struct.fields().size());
        for (Object field : struct.fields()) {
          fields.add(plain(field));
        }
        yield new NestedTestValues.Struct(fields);
      }
      default -> value;
    };
  }
}
