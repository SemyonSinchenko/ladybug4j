package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Source-parallel plain walks (relational operators spec "Recursive extend sources"): a walk with
 * many sources run on every worker returns the rows of the serial walk, as every walk, distinct
 * walks and weighted walks, masked or not, from either end.
 */
@Timeout(300)
class ParallelWalkSourcesTest {

  private static final int ACCOUNTS = 2000;

  private static final InMemoryStorage STORAGE = storage();

  /**
   * Account {@code a} has kind {@code a % 4} and transfers to {@code (a * 7 + 3) % ACCOUNTS} and
   * {@code (a + 1) % ACCOUNTS} with amount {@code a % 100}, null when {@code a % 9 == 0}; every
   * tenth account also has a self loop, and every fifteenth a parallel second transfer. Account
   * {@code ACCOUNTS - 1} has no outgoing transfers. Stored in both directions.
   */
  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "Account",
                "id",
                property("id", LogicalTypeId.INT64),
                property("kind", LogicalTypeId.INT64))
            .rel(
                "Transfer",
                "Account",
                "Account",
                TestCatalog.StoredDirections.BOTH,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("amount", LogicalTypeId.INT64));
    Object[] ids = new Object[ACCOUNTS];
    Object[] kinds = new Object[ACCOUNTS];
    for (int a = 0; a < ACCOUNTS; a++) {
      ids[a] = (long) a;
      kinds[a] = (long) (a % 4);
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Account", "id", ids)
            .column("Account", "kind", kinds);
    for (int a = 0; a < ACCOUNTS - 1; a++) {
      Long amount = a % 9 == 0 ? null : (long) (a % 100);
      tables.edge("Transfer", a, (a * 7 + 3) % ACCOUNTS, amount);
      tables.edge("Transfer", a, (a + 1) % ACCOUNTS, amount);
      if (a % 10 == 0) {
        tables.edge("Transfer", a, a, amount);
      }
      if (a % 15 == 0) {
        tables.edge("Transfer", a, (a + 1) % ACCOUNTS, 75L);
      }
    }
    return InMemoryStorage.of(tables.build());
  }

  private static InMemoryQueries.Outcome run(
      String query, PassSequence sequence, ExecutionOptions options) {
    return InMemoryQueries.execute(
        STORAGE,
        InMemoryStatistics.of(STORAGE),
        query,
        options,
        CodegenOptions.defaults(),
        sequence);
  }

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> copy = new ArrayList<>();
    for (List<Object> row : rows) {
      copy.add(row.toString());
    }
    copy.sort(null);
    return copy;
  }

  private static int extendId(InMemoryQueries.Outcome outcome) {
    for (String line : outcome.plan().explain().lines().toList()) {
      String trimmed = line.strip();
      int space = trimmed.indexOf(' ');
      if (trimmed.startsWith("#") && trimmed.startsWith("RECURSIVE_EXTEND", space + 1)) {
        return Integer.parseInt(trimmed.substring(1, space));
      }
    }
    throw new AssertionError("no recursive extend\n" + outcome.plan().explain());
  }

  /**
   * Runs {@code query} serially at one worker and source-parallel at four, and compares the rows as
   * multisets; {@code parallel} is whether the four-worker walk ran its sources in parallel.
   */
  private static void assertSameRows(String query, PassSequence sequence, boolean parallel) {
    InMemoryQueries.Outcome serial = run(query, sequence, ExecutionOptions.withThreads(1));
    List<String> expected = sorted(serial.rows());
    assertFalse(expected.isEmpty(), query);
    for (boolean enabled : new boolean[] {false, true}) {
      InMemoryQueries.Outcome outcome =
          run(query, sequence, ExecutionOptions.withThreads(4).withParallelWalkSources(enabled));
      String label = query + " at 4 workers, parallel sources " + enabled;
      assertEquals(expected, sorted(outcome.rows()), label + "\n" + outcome.plan().explain());
      assertEquals(
          enabled && parallel ? 1 : 0,
          outcome.profile().get(QueryProfile.Metric.PARALLEL_SOURCE_WALKS, extendId(outcome)),
          label + "\n" + outcome.plan().explain());
    }
  }

  private static final PassSequence DEFAULT = OptimizerRules.none().sequence();

  @Test
  void everyWalkOfEveryLength() {
    assertSameRows(
        "MATCH (a:Account)-[:Transfer*1..3]->(b:Account) RETURN a.id, b.id", DEFAULT, true);
    assertSameRows(
        "MATCH (a:Account)-[:Transfer*0..2]->(b:Account) RETURN a.id, b.id", DEFAULT, true);
  }

  @Test
  void stepPredicatesAndNulls() {
    assertSameRows(
        "MATCH (a:Account)-[:Transfer*2..3 (r, _ | WHERE r.amount >= 40 OR r.amount IS NULL)]->"
            + "(b:Account) RETURN a.id, b.id",
        DEFAULT,
        true);
  }

  @Test
  void weightedAndDistinctWalks() {
    assertSameRows(
        "MATCH (a:Account)-[:Transfer*1..4]->(b:Account) RETURN a.kind, count(*)", DEFAULT, true);
    assertSameRows(
        "MATCH (a:Account)-[:Transfer*2..3]->(b:Account) RETURN count(DISTINCT a), count(*)",
        OptimizerRules.of(List.of("DistinctRecursiveWalks"), List.of(), List.of()).sequence(),
        true);
  }

  @Test
  void maskedSourcesAndFewSources() {
    assertSameRows(
        "MATCH (a:Account)-[:Transfer*1..2]->(b:Account) WHERE a.kind = 1 RETURN a.id, b.id",
        DEFAULT,
        true);
    // Twenty sources are fewer than the per-slot minimum: the walk stays serial.
    assertSameRows(
        "MATCH (a:Account)-[:Transfer*1..2]->(b:Account) WHERE a.id < 20 RETURN a.id, b.id",
        DEFAULT,
        false);
  }

  @Test
  void aWalkFromTheSmallerEnd() {
    assertSameRows(
        "MATCH (a:Account)-[:Transfer*1..3]->(b:Account) WHERE b.id < 400" + " RETURN a.id, b.id",
        DEFAULT,
        true);
  }
}
