package io.github.semyonsinchenko.ladybug4j.main.nested;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Seeded differential test of the struct, map and union functions and comparisons: random structs,
 * maps, and unions with null parents, null fields, null keys and values, null members, and
 * duplicate keys, projected after filters that leave all, sparse, and dense selections, next to
 * flat constants, against the independent row reference evaluator, which calls the same per-value
 * definitions over one-row vectors with its own row, null, and loop handling. The interpreted,
 * eager, and adaptive tiers must each return the reference values and first error.
 */
@Timeout(600)
class NestedDifferentialTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final int ROWS = 1200;
  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final List<String> FILTERS =
      List.of("", "WHERE n.k > 2 ", "WHERE n.id > 5 AND n.k <> 0 ");

  private static final List<String> EXPRESSIONS =
      List.of(
          "{a: n.k, b: n.s}",
          "n.st.a",
          "struct_extract(n.st, 'B')",
          "{q: n.st, r: n.u}.r",
          "n.st = n.su",
          "n.st < n.su",
          "n.st >= n.su",
          "n.st <> {a: n.k, b: n.s}",
          "{a: 1, b: 'b'} <= n.st",
          "list_contains([n.st, {a: 1, b: 'a'}], n.su)",
          "[n.st, n.su][n.k]",
          "map_extract(n.mp, n.s)",
          "map_keys(n.mp)",
          "map_values(n.mp)",
          "size(n.mp)",
          "n.mp = map(['a'], [n.k])",
          "n.mp < n.mp2",
          "map([n.s, 'z'], [n.k, n.id])",
          "map(map_keys(n.mp), [n.k])",
          "union_value(v := n.k)",
          "union_tag(n.u)",
          "union_extract(n.u, 'y')",
          "union_extract(n.u, 'x')",
          "n.u = n.u2",
          "n.u > n.u2");

  private static final LogicalType STRUCT =
      LogicalType.struct(
          List.of(
              new StructField("a", LogicalType.INT64), new StructField("b", LogicalType.STRING)));
  private static final LogicalType MAP = LogicalType.map(LogicalType.STRING, LogicalType.INT64);
  private static final LogicalType UNION =
      LogicalType.union(
          List.of(
              new StructField("x", LogicalType.INT64), new StructField("y", LogicalType.STRING)));

  private record Table(InMemoryTables tables, Map<String, List<Object>> columns) {}

  private static Table table(long seed) {
    Random random = new Random(seed);
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("k", LogicalTypeId.INT64),
                property("s", LogicalTypeId.STRING),
                property("st", LogicalTypeId.STRING),
                property("su", LogicalTypeId.STRING),
                property("mp", LogicalTypeId.STRING),
                property("mp2", LogicalTypeId.STRING),
                property("u", LogicalTypeId.STRING),
                property("u2", LogicalTypeId.STRING))
            .build();
    for (String struct : List.of("st", "su")) {
      catalog = InMemoryTables.withPropertyType(catalog, "T", struct, STRUCT);
    }
    for (String map : List.of("mp", "mp2")) {
      catalog = InMemoryTables.withPropertyType(catalog, "T", map, MAP);
    }
    for (String union : List.of("u", "u2")) {
      catalog = InMemoryTables.withPropertyType(catalog, "T", union, UNION);
    }
    Map<String, List<Object>> columns = new HashMap<>();
    for (String name : List.of("id", "k", "s", "st", "su", "mp", "mp2", "u", "u2")) {
      columns.put(name, new ArrayList<>());
    }
    Supplier<Object> letter = () -> String.valueOf((char) ('a' + random.nextInt(3)));
    for (int row = 0; row < ROWS; row++) {
      columns.get("id").add((long) row);
      columns.get("k").add(random.nextInt(12) == 0 ? null : (long) (random.nextInt(7) - 2));
      columns.get("s").add(random.nextInt(9) == 0 ? null : letter.get());
      for (String struct : List.of("st", "su")) {
        columns
            .get(struct)
            .add(
                random.nextInt(10) == 0
                    ? null
                    : NestedTestValues.struct(
                        random.nextInt(6) == 0 ? null : (long) random.nextInt(3),
                        random.nextInt(6) == 0 ? null : letter.get()));
      }
      for (String map : List.of("mp", "mp2")) {
        columns.get(map).add(randomMap(random, letter));
      }
      for (String union : List.of("u", "u2")) {
        columns.get(union).add(randomUnion(random, letter));
      }
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    for (Map.Entry<String, List<Object>> column : columns.entrySet()) {
      builder.column("T", column.getKey(), column.getValue().toArray());
    }
    return new Table(builder.build(), columns);
  }

  private static Object randomMap(Random random, Supplier<Object> letter) {
    if (random.nextInt(10) == 0) {
      return null;
    }
    int size = random.nextInt(5);
    List<Object> entries = new ArrayList<>(size);
    for (int i = 0; i < size; i++) {
      entries.add(
          NestedTestValues.struct(
              random.nextInt(8) == 0 ? null : letter.get(),
              random.nextInt(8) == 0 ? null : (long) random.nextInt(5)));
    }
    return entries;
  }

  private static Object randomUnion(Random random, Supplier<Object> letter) {
    if (random.nextInt(10) == 0) {
      return null;
    }
    int tag = random.nextInt(2);
    Object value =
        random.nextInt(8) == 0 ? null : tag == 0 ? (Object) (long) random.nextInt(3) : letter.get();
    return NestedTestValues.union(tag, value);
  }

  /** The reference form of a table value: strings as byte strings, nested values element-wise. */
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
      case NestedTestValues.Struct struct -> {
        List<Object> fields = new ArrayList<>();
        for (Object field : struct.fields()) {
          fields.add(reference(field));
        }
        yield new NestedTestValues.Struct(fields);
      }
      case NestedTestValues.Union union ->
          new NestedTestValues.Union(union.tag(), reference(union.value()));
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
      case NestedTestValues.Struct struct -> {
        List<Object> fields = new ArrayList<>();
        for (Object field : struct.fields()) {
          fields.add(executed(field));
        }
        yield new NestedTestValues.Struct(fields);
      }
      case NestedTestValues.Union union ->
          new NestedTestValues.Union(union.tag(), executed(union.value()));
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
  void nestedFunctionsAgreeWithTheRowReferenceEvaluatorInEveryTier() {
    int compared = 0;
    for (long seed : new long[] {11203, 11204}) {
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
    assertTrue(compared > 30_000, "compared " + compared + " values");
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
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    int compared = 0;
    for (CodegenOptions.Mode mode : MODES) {
      String context = mode + " " + query;
      if (oracle.failed()) {
        RuntimeException failure =
            assertThrows(RuntimeException.class, () -> execute(storage, plan, mode), context);
        ExpressionEvaluationException evaluation = null;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
          if (cause instanceof ExpressionEvaluationException found) {
            evaluation = found;
          }
        }
        if (evaluation == null) {
          throw new AssertionError(context + " failed without an evaluation error", failure);
        }
        assertEquals(oracle.failure().nativeMessage(), evaluation.nativeMessage(), context);
        // The in-memory scan keeps table order in one chunk, so a row's position is its id.
        assertEquals(ids.get(oracle.failedRow()).intValue(), evaluation.row(), context + ": row");
        compared++;
        continue;
      }
      List<List<Object>> result = new ArrayList<>(execute(storage, plan, mode));
      result.sort((a, b) -> Long.compare((Long) a.getFirst(), (Long) b.getFirst()));
      assertEquals(ids.size(), result.size(), context);
      for (int i = 0; i < result.size(); i++) {
        assertEquals(ids.get(i), result.get(i).getFirst(), context);
        assertEquals(
            oracle.values().get(i), executed(result.get(i).get(1)), context + " id " + ids.get(i));
      }
      compared += result.size();
    }
    return compared;
  }

  /** Executes {@code plan} with stages prepared in {@code mode} and one worker. */
  private static List<List<Object>> execute(
      InMemoryStorage storage, PhysicalPlan plan, CodegenOptions.Mode mode) {
    CodegenBackend backend =
        new CodegenBackend(CodegenOptions.defaults().withMode(mode).withAdaptiveBatchThreshold(1));
    try {
      StatementStages stages = backend.prepare(plan);
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(1);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("nested differential", ScopeRole.QUERY);
        ExecutionContext context =
            ExecutionContext.create(
                transaction,
                governor,
                scope,
                ExecutionOptions.withThreads(1),
                stages.bindingsForExecution());
        ResultBatches.Drained table;
        try {
          table = ResultBatches.execute(scheduler, plan, context);
        } finally {
          scope.close();
        }
        try (table) {
          return PipelineFixture.rows(table);
        }
      } finally {
        governor.close();
      }
    } finally {
      PipelineFixture.closeBackend(backend);
    }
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
