package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 119 end to end: OR, IS NULL, INT64 arithmetic and CASE over an in-memory table, with 1 and
 * 3 workers in interpreted, eager and adaptive execution, against hand-derived results.
 *
 * <p>Table {@code P(id, x, b)} of {@code N} rows: {@code x = id % 7 - 3}, null when {@code id % 11
 * == 0}; {@code b = id % 2 == 0}, null when {@code id % 3 == 0}.
 */
@Timeout(300)
class BooleanArithmeticCaseQueriesTest {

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
                property("x", LogicalTypeId.INT64),
                property("b", LogicalTypeId.BOOL))
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[N];
    Object[] xs = new Object[N];
    Object[] bs = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      xs[i] = x(i);
      bs[i] = b(i);
    }
    builder.column("P", "id", ids).column("P", "x", xs).column("P", "b", bs);
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static Long x(int id) {
    return id % 11 == 0 ? null : (long) (id % 7 - 3);
  }

  private static Boolean b(int id) {
    return id % 3 == 0 ? null : id % 2 == 0;
  }

  /** Rows of {@code query} in {@code mode} with {@code threads} workers. */
  private static List<List<Object>> run(String query, CodegenOptions.Mode mode, int threads) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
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
        MemoryScope scope = MemoryScope.create("change 119 queries", ScopeRole.QUERY);
        ExecutionContext context =
            ExecutionContext.create(
                transaction,
                governor,
                scope,
                ExecutionOptions.withThreads(threads),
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
        // Counters are back at baseline after success and after failure alike.
        assertEquals(0, governor.outstandingBytes(), query);
        governor.close();
      }
    } finally {
      PipelineFixture.closeBackend(backend);
    }
  }

  private static void assertRows(String query, List<String> expected) {
    List<String> sortedExpected = new ArrayList<>(expected);
    sortedExpected.sort(null);
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        List<String> actual = new ArrayList<>();
        for (List<Object> row : run(query, mode, threads)) {
          actual.add(row.toString());
        }
        actual.sort(null);
        assertEquals(sortedExpected, actual, mode + ", " + threads + " workers: " + query);
      }
    }
  }

  private static String row(Object... values) {
    return java.util.Arrays.asList(values).toString();
  }

  @Test
  void orAndIsNullFilters() {
    List<String> ends = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      if (i < 5 || i > N - 3) {
        ends.add(row((long) i));
      }
    }
    assertRows("MATCH (p:P) WHERE p.id < 5 OR p.id > " + (N - 3) + " RETURN p.id", ends);
    long nulls = 0;
    long orRows = 0;
    for (int i = 0; i < N; i++) {
      nulls += x(i) == null ? 1 : 0;
      orRows += Boolean.TRUE.equals(b(i)) || x(i) == null ? 1 : 0;
    }
    // IS NULL is a column predicate (a zone-map hint); the CASE form is not one.
    assertRows("MATCH (p:P) WHERE p.x IS NULL RETURN count(*)", List.of(row(nulls)));
    assertRows(
        "MATCH (p:P) WHERE CASE WHEN p.x IS NULL THEN true ELSE false END RETURN count(*)",
        List.of(row(nulls)));
    assertRows("MATCH (p:P) WHERE p.b OR p.x IS NULL RETURN count(*)", List.of(row(orRows)));
    assertRows("MATCH (p:P) WHERE p.id / 0 = 1 OR true RETURN count(*)", List.of(row((long) N)));
  }

  @Test
  void arithmeticProjectionsAndFilters() {
    List<String> projected = new ArrayList<>();
    for (long i = 0; i < 5; i++) {
      projected.add(row(i * 2 + 1, i % 3, -i, i - 4294967296L * 3));
    }
    assertRows(
        "MATCH (p:P) WHERE p.id < 5 RETURN p.id * 2 + 1, p.id % 3, -p.id, p.id - 4294967296 * 3",
        projected);
    assertRows(
        "MATCH (p:P) WHERE p.id * 3 > " + (3 * (N - 3)) + " RETURN p.id",
        List.of(row((long) N - 2), row((long) N - 1)));
    assertRows(
        "MATCH (p:P) WHERE p.id = 0 RETURN list_transform([1, 2, NULL], x -> x * 2 + 1)",
        List.of(row(java.util.Arrays.asList(3L, 5L, null))));
  }

  @Test
  void anOverflowFailsTheQueryAndReleasesEverything() {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        QueryExecutionException failure =
            assertThrows(
                QueryExecutionException.class,
                () -> run("MATCH (p:P) RETURN p.id * 9223372036854775807", mode, threads));
        assertTrue(
            failure.getMessage().contains("Value ")
                && failure
                    .getMessage()
                    .contains(" * 9223372036854775807 is not within INT64 range."),
            mode + ", " + threads + ": " + failure.getMessage());
      }
    }
  }

  @Test
  void caseQueries() {
    List<String> guarded = new ArrayList<>();
    for (long i = 0; i < 6; i++) {
      guarded.add(row(i, i % 3 == 0 ? 0L : 6 / (i % 3)));
    }
    assertRows(
        "MATCH (p:P) WHERE p.id < 6 RETURN p.id,"
            + " CASE WHEN p.id % 3 = 0 THEN 0 ELSE 6 / (p.id % 3) END",
        guarded);
    // The guarded division runs over every row of every batch without dividing by zero.
    assertRows(
        "MATCH (p:P) WHERE CASE WHEN p.x = 0 THEN false ELSE 12 / p.x > 0 END RETURN count(*)",
        List.of(row(positiveX())));
    long none = 0;
    long big = 0;
    long small = 0;
    long negative = 0;
    for (int i = 0; i < N; i++) {
      Long value = x(i);
      if (value == null) {
        none++;
      } else if (value > 0) {
        if (value > 2) {
          big++;
        } else {
          small++;
        }
      } else {
        negative++;
      }
    }
    assertRows(
        "MATCH (p:P) RETURN CASE WHEN p.x IS NULL THEN 'none' WHEN p.x > 0 THEN"
            + " CASE WHEN p.x > 2 THEN 'big' ELSE 'small' END ELSE 'neg' END AS k, count(*)",
        List.of(row("none", none), row("big", big), row("small", small), row("neg", negative)));
    assertRows(
        "MATCH (p:P) RETURN CASE WHEN count(*) > 100 THEN 'many' ELSE 'few' END",
        List.of(row("many")));
    assertRows(
        "MATCH (p:P) WITH CASE WHEN p.id < 10 THEN 1 ELSE 0 END AS small WHERE small = 1"
            + " RETURN count(*)",
        List.of(row(10L)));
    assertRows(
        "MATCH (p:P) WHERE p.id < 3 RETURN p.id, CASE WHEN p.id < 2 THEN [p.id, 1] END",
        List.of(
            row(0L, java.util.Arrays.asList(0L, 1L)),
            row(1L, java.util.Arrays.asList(1L, 1L)),
            row(2L, null)));
  }

  /**
   * Change 135.15, D2: a right operand that may raise runs only where the left leaves the result
   * undecided, so a zero divisor guarded by the left operand fails no query in any mode.
   */
  @Test
  void aGuardedDivisionInAndOrOrNeverDividesByZero() {
    long positive = 0;
    long nonPositive = 0;
    long nulls = 0;
    for (int i = 0; i < N; i++) {
      Long value = x(i);
      if (value == null) {
        nulls++;
      } else if (value > 0) {
        positive++;
      } else {
        nonPositive++;
      }
    }
    assertRows(
        "MATCH (p:P) RETURN p.x <> 0 AND 12 / p.x > 0 AS k, count(*)",
        List.of(row(true, positive), row(false, nonPositive), row(null, nulls)));
    assertRows(
        "MATCH (p:P) RETURN p.x = 0 OR 12 / p.x < 0 AS k, count(*)",
        List.of(row(true, N - nulls - positive), row(false, positive), row(null, nulls)));
    assertRows(
        "MATCH (p:P) WHERE p.x = 0 OR 12 / p.x > 0 RETURN count(*)",
        List.of(row(positive + countX(0))));
    // Two conjuncts of one WHERE: the division is an equality, which native and the old
    // equality-first order applied before its guard, so x = 0 divided by zero.
    long twos = 0;
    for (int i = 0; i < N; i++) {
      Long value = x(i);
      twos += value != null && value != 0 && 12 / value == 6 ? 1 : 0;
    }
    assertRows("MATCH (p:P) WHERE p.x <> 0 AND 12 / p.x = 6 RETURN count(*)", List.of(row(twos)));
  }

  /**
   * The query pair of upstream issue LadybugDB/ladybug#1660: native answers the AND form only
   * because it applies each conjunct as a separate filter, and fails the OR form; both succeed
   * here.
   */
  @Test
  void bothFormsOfTheGuardedDivisionOfIssue1660Succeed() {
    List<String> andRows = new ArrayList<>();
    List<String> orRows = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      Long value = x(i);
      if (value != null && value != 0 && 10 / value > 1) {
        andRows.add(row((long) i));
      }
      if (value != null && (value == 0 || 10 / value > 1)) {
        orRows.add(row((long) i));
      }
    }
    assertRows("MATCH (p:P) WHERE p.x <> 0 AND 10 / p.x > 1 RETURN p.id", andRows);
    assertRows("MATCH (p:P) WHERE p.x = 0 OR 10 / p.x > 1 RETURN p.id", orRows);
  }

  private static long countX(long wanted) {
    long count = 0;
    for (int i = 0; i < N; i++) {
      count += Long.valueOf(wanted).equals(x(i)) ? 1 : 0;
    }
    return count;
  }

  /** Change 135.15, N1: a null WHEN value of a simple CASE matches no row (native matches all). */
  @Test
  void aNullWhenValueOfASimpleCaseMatchesNothing() {
    assertRows(
        "MATCH (p:P) RETURN CASE p.x WHEN NULL THEN 'n' ELSE 'e' END AS k, count(*)",
        List.of(row("e", (long) N)));
    long ones = 0;
    for (int i = 0; i < N; i++) {
      ones += Long.valueOf(1).equals(x(i)) ? 1 : 0;
    }
    assertRows(
        "MATCH (p:P) RETURN CASE p.x WHEN NULL THEN 'n' WHEN 1 THEN 'one' END AS k, count(*)",
        List.of(row("one", ones), row(null, N - ones)));
  }

  private static long positiveX() {
    long count = 0;
    for (int i = 0; i < N; i++) {
      Long value = x(i);
      count += value != null && value != 0 && 12 / value > 0 ? 1 : 0;
    }
    return count;
  }
}
