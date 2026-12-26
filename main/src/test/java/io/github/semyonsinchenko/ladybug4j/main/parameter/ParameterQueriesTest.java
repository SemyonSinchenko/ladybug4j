package io.github.semyonsinchenko.ladybug4j.main.parameter;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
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
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End to end, parameterized queries over an in-memory graph return hand-derived results with 1 and
 * 3 workers in interpreted, eager and adaptive execution, and a cancelled parameterized execution
 * leaves its counters at their baseline.
 *
 * <p>Graph: {@code N} persons {@code P(id, grp = id % 4)}; person {@code i} knows {@code i + 1}
 * unless {@code i % 3 == 2} or {@code i} is the last person.
 */
@Timeout(300)
class ParameterQueriesTest {

  private static final int N = 3000;
  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static InMemoryTables tables;
  private static InMemoryStorage storage;

  @BeforeAll
  static void createTables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("grp", LogicalTypeId.INT64))
            .rel("K", "P", "P")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[N];
    Object[] groups = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 4);
    }
    builder.column("P", "id", ids).column("P", "grp", groups);
    for (int i = 0; i + 1 < N; i++) {
      if (knows(i)) {
        builder.edge("K", i, i + 1);
      }
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static boolean knows(int i) {
    return i % 3 != 2 && i + 1 < N;
  }

  private static ParameterValues int64s(Object... namesAndValues) {
    Map<String, BoundValue> values = new LinkedHashMap<>();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      values.put(
          (String) namesAndValues[i], BoundValue.IntegerValue.int64((Long) namesAndValues[i + 1]));
    }
    return ParameterValues.of(values);
  }

  private static List<String> names(String query) {
    return ((RegularQuery) Parser.parseQuery(query).getFirst()).parameterNames();
  }

  /** Rows of {@code plan} with {@code values} in {@code mode} with {@code threads} workers. */
  private static List<String> run(
      PhysicalPlan plan,
      String query,
      ParameterValues values,
      CodegenOptions.Mode mode,
      int threads) {
    CodegenBackend backend =
        new CodegenBackend(
            CodegenOptions.defaults()
                .withMode(mode)
                .withAdaptiveTimeBudget(java.time.Duration.ZERO));
    try {
      StatementStages stages = backend.prepare(plan);
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("parameter queries", ScopeRole.QUERY);
        ExecutionContext context =
            ExecutionContext.create(
                transaction,
                governor,
                scope,
                ExecutionOptions.withThreads(threads),
                stages.bindingsForExecution(),
                0,
                ExpressionMapper.executionParameters(names(query), values));
        ResultBatches.Drained table;
        try {
          table = ResultBatches.execute(scheduler, plan, context);
        } finally {
          scope.close();
        }
        try (table) {
          List<String> rows = new ArrayList<>();
          for (List<Object> row : PipelineFixture.rows(table)) {
            rows.add(row.toString());
          }
          rows.sort(null);
          return rows;
        }
      } finally {
        assertEquals(0, governor.outstandingBytes(), query);
        governor.close();
      }
    } finally {
      PipelineFixture.closeBackend(backend);
    }
  }

  /** Every tier and worker count returns {@code expected} for every value set in order. */
  private static void assertRows(
      String query, List<ParameterValues> values, List<List<String>> expected) {
    for (int v = 0; v < values.size(); v++) {
      PhysicalPlan plan =
          InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query, values.get(v));
      List<String> sorted = new ArrayList<>(expected.get(v));
      sorted.sort(null);
      for (CodegenOptions.Mode mode : MODES) {
        for (int threads : new int[] {1, 3}) {
          assertEquals(
              sorted,
              run(plan, query, values.get(v), mode, threads),
              mode
                  + ", "
                  + threads
                  + " workers, values "
                  + v
                  + ": "
                  + query
                  + "\n"
                  + plan.explain());
        }
      }
    }
  }

  private static String row(Object... values) {
    return Arrays.asList(values).toString();
  }

  @Test
  void primaryKeyLookup() {
    String query = "MATCH (p:P) WHERE p.id = $id RETURN p.id, p.grp";
    String explain =
        InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query, int64s("id", 1L))
            .explain();
    assertTrue(explain.contains("PRIMARY_KEY_SCAN"), explain);
    assertRows(
        query,
        List.of(int64s("id", 1234L), int64s("id", 7L), int64s("id", -1L)),
        List.of(List.of(row(1234L, 2L)), List.of(row(7L, 3L)), List.of()));
  }

  @Test
  void filterOverAScan() {
    String query = "MATCH (p:P) WHERE p.grp = $g AND p.id < $max RETURN p.id";
    List<String> ones = new ArrayList<>();
    List<String> threes = new ArrayList<>();
    for (long i = 0; i < 100; i++) {
      if (i % 4 == 1) {
        ones.add(row(i));
      }
      if (i < 50 && i % 4 == 3) {
        threes.add(row(i));
      }
    }
    assertRows(
        query,
        List.of(int64s("g", 1L, "max", 100L), int64s("g", 3L, "max", 50L)),
        List.of(ones, threes));
  }

  @Test
  void aggregateFilter() {
    String query =
        "MATCH (p:P) WHERE p.id >= $from WITH p.grp AS g, count(*) AS c WHERE c > $min RETURN g, c";
    // From 2000, each group holds 250 persons.
    assertRows(
        query,
        List.of(int64s("from", 2000L, "min", 0L), int64s("from", 2000L, "min", 250L)),
        List.of(List.of(row(0L, 250L), row(1L, 250L), row(2L, 250L), row(3L, 250L)), List.of()));
  }

  @Test
  void parameterInWith() {
    String query =
        "MATCH (p:P) WITH p, p.id + $offset AS shifted WHERE shifted < $bound RETURN p.id, shifted";
    List<String> expected = new ArrayList<>();
    for (long i = 0; i < 5; i++) {
      expected.add(row(i, i + 10));
    }
    assertRows(query, List.of(int64s("offset", 10L, "bound", 15L)), List.of(expected));
  }

  @Test
  void parameterInExistsAndCount() {
    String exists =
        "MATCH (a:P) WHERE a.id < 30 AND EXISTS { MATCH (a)-[:K]->(b:P) WHERE b.grp = $g }"
            + " RETURN a.id";
    List<String> existing = new ArrayList<>();
    for (int a = 0; a < 30; a++) {
      if (knows(a) && (a + 1) % 4 == 0) {
        existing.add(row((long) a));
      }
    }
    assertRows(exists, List.of(int64s("g", 0L)), List.of(existing));
    String count =
        "MATCH (a:P) WHERE a.id < 10 RETURN a.id, COUNT { MATCH (a)-[:K]->(b:P) WHERE b.id > $min"
            + " }";
    List<String> counted = new ArrayList<>();
    for (int a = 0; a < 10; a++) {
      counted.add(row((long) a, knows(a) && a + 1 > 5 ? 1L : 0L));
    }
    assertRows(count, List.of(int64s("min", 5L)), List.of(counted));
  }

  @Test
  void parameterLimit() {
    String query = "MATCH (p:P) RETURN p.id ORDER BY p.id LIMIT $n";
    List<List<String>> expected = new ArrayList<>();
    for (long n : new long[] {7, 2}) {
      List<String> rows = new ArrayList<>();
      for (long i = 0; i < n; i++) {
        rows.add(row(i));
      }
      expected.add(rows);
    }
    assertRows(query, List.of(int64s("n", 7L), int64s("n", 2L)), expected);
  }

  @Test
  void cancelledParameterizedExecutionLeavesCountersAtBaseline() {
    String query = "MATCH (a:P)-[:K]->(b:P) WHERE a.grp = $g RETURN a.id, b.id";
    ParameterValues values = int64s("g", 1L);
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query, values);
    ExecutionParameters parameters = ExpressionMapper.executionParameters(names(query), values);
    for (int threads : new int[] {1, 3}) {
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("parameter cancel", ScopeRole.QUERY);
        try {
          ExecutionContext context =
              ExecutionContext.create(
                  transaction,
                  governor,
                  scope,
                  ExecutionOptions.withThreads(threads),
                  io.github.semyonsinchenko.ladybug4j.processor.StageBindings.NONE,
                  0,
                  parameters);
          context.cancel();
          QueryExecutionException cancelled =
              assertThrows(
                  QueryExecutionException.class,
                  () -> ResultBatches.execute(scheduler, plan, context).close());
          assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
        } finally {
          scope.close();
        }
      }
      assertEquals(0, governor.outstandingBytes(), threads + " workers: native bytes");
      MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
      assertEquals(0, snapshot.reservedBytes(), threads + " workers: reservations");
      assertEquals(0, snapshot.ownersOutstanding(), threads + " workers: owners");
      assertEquals(0, snapshot.leasesOutstanding(), threads + " workers: leases");
      governor.close();
    }
  }
}
