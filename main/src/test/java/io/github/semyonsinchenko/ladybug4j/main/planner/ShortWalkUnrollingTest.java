package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The rule {@code UnrollShortWalks} (optimizer rules spec "Short walk unrolling rule"): a fixed
 * length walk whose path nothing reads is planned as a chain of extensions and returns the multiset
 * of the recursive plan at one and several workers; every other recursive form keeps its recursive
 * extension.
 */
@Timeout(300)
class ShortWalkUnrollingTest {

  private static final int ACCOUNTS = 300;

  private static final InMemoryStorage STORAGE = storage();
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("UnrollShortWalks")).sequence();

  /**
   * Account {@code a} has kind {@code a % 4} and transfers to {@code (a * 7 + 3) % ACCOUNTS} and
   * {@code (a + 1) % ACCOUNTS} with amount {@code a % 100}, null when {@code a % 9 == 0}; every
   * tenth account also has a self loop, and every fifteenth a parallel second transfer to {@code (a
   * + 1) % ACCOUNTS} with amount 75. Account 299 has no outgoing transfers.
   */
  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "Account",
                "id",
                property("id", LogicalTypeId.INT64),
                property("kind", LogicalTypeId.INT64))
            .rel("Transfer", "Account", "Account", property("amount", LogicalTypeId.INT64));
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

  private static InMemoryQueries.Outcome run(String query, PassSequence sequence, int threads) {
    return InMemoryQueries.execute(
        STORAGE,
        InMemoryStatistics.of(STORAGE),
        query,
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults(),
        sequence);
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort(Comparator.comparing(Object::toString));
    return copy;
  }

  private static boolean recursive(InMemoryQueries.Outcome outcome) {
    return outcome.plan().explain().contains("RECURSIVE_EXTEND");
  }

  /**
   * Runs {@code query} natively and under the rule at 1 and 4 workers and compares the rows as
   * multisets; {@code unrolled} is whether the ruled plan has no recursive extension left.
   */
  private static void assertSameRows(String query, boolean unrolled) {
    InMemoryQueries.Outcome nativePlan = run(query, PassSequence.nativeOrder(), 1);
    assertTrue(recursive(nativePlan), nativePlan.plan().explain());
    List<List<Object>> expected = sorted(nativePlan.rows());
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome ruled = run(query, RULE, threads);
      String explain = ruled.plan().explain();
      assertEquals(unrolled, !recursive(ruled), explain);
      assertEquals(
          expected, sorted(ruled.rows()), query + " at " + threads + " workers\n" + explain);
    }
  }

  @Test
  void aFixedLengthWalkWithAStepPredicateCountsTheSameWalks() {
    assertSameRows(
        "MATCH p = (a:Account)-[:Transfer*2..2 (r, _ | WHERE r.amount >= 50)]->(b:Account)"
            + " RETURN count(DISTINCT a) AS accounts",
        true);
    assertSameRows(
        "MATCH p = (a:Account)-[:Transfer*2..2 (r, _ | WHERE r.amount >= 50)]->(b:Account)"
            + " RETURN count(*)",
        true);
  }

  @Test
  void everyLengthUpToFourReturnsTheSameRows() {
    for (int length = 1; length <= 4; length++) {
      assertSameRows(
          "MATCH (a:Account)-[:Transfer*"
              + length
              + ".."
              + length
              + "]->(b:Account) WHERE a.kind = 1 RETURN a.id, b.id",
          true);
    }
  }

  @Test
  void nullsInThePredicateColumnAndBackwardWalks() {
    assertSameRows(
        "MATCH (b:Account)<-[e:Transfer*3..3 (r, _ | WHERE r.amount IS NULL OR r.amount < 20)]-"
            + "(a:Account) WHERE b.kind = 2 RETURN a.id, b.id, a.kind",
        true);
  }

  @Test
  void selfLoopsAndParallelEdgesCountEveryWalk() {
    assertSameRows(
        "MATCH (a:Account)-[:Transfer*2..2]->(b:Account) WHERE a.id % 15 = 0 OR a.id % 10 = 0"
            + " RETURN a.id, b.id",
        true);
  }

  @Test
  void anEmptyInputReturnsNoRows() {
    assertSameRows(
        "MATCH (a:Account)-[:Transfer*2..2]->(b:Account) WHERE a.id > 10000 RETURN count(*)", true);
  }

  @Test
  void otherRecursiveFormsStayRecursive() {
    for (String query :
        List.of(
            "MATCH p = (a:Account)-[:Transfer*2..2]->(b:Account) WHERE a.kind = 1"
                + " RETURN a.id, length(p)",
            "MATCH p = (a:Account)-[:Transfer*2..2]->(b:Account) WHERE a.kind = 1"
                + " RETURN size(nodes(p))",
            "MATCH (a:Account)-[e:Transfer*2..2]->(b:Account) WHERE a.kind = 1 RETURN e",
            "MATCH (a:Account)-[:Transfer* TRAIL 2..2]->(b:Account) WHERE a.kind = 1"
                + " RETURN count(*)",
            "MATCH (a:Account)-[:Transfer* ACYCLIC 2..2]->(b:Account) WHERE a.kind = 1"
                + " RETURN count(*)",
            "MATCH (a:Account)-[:Transfer*2..3]->(b:Account) WHERE a.kind = 1 RETURN count(*)",
            "MATCH (a:Account)-[:Transfer*5..5]->(b:Account) WHERE a.kind = 1 RETURN count(*)",
            "MATCH (a:Account)-[:Transfer*2..2 (r, n | WHERE n.kind <> 0)]->(b:Account)"
                + " WHERE a.kind = 1 RETURN count(*)",
            "MATCH (a:Account)-[:Transfer*2..2]-(b:Account) WHERE a.kind = 1 RETURN count(*)")) {
      assertSameRows(query, false);
    }
  }

  @Test
  void anOptionalWalkStaysRecursive() {
    InMemoryQueries.Outcome ruled =
        run(
            "MATCH (a:Account) WHERE a.id < 5 OPTIONAL MATCH (a)-[:Transfer*2..2]->(b:Account)"
                + " RETURN a.id, count(b)",
            RULE,
            1);
    assertFalse(!recursive(ruled), ruled.plan().explain());
  }
}
