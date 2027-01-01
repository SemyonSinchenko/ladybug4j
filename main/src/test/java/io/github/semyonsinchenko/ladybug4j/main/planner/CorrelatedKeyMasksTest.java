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
 * The rule {@code CorrelatedKeyMasks} (optimizer rules spec "Correlated key masks rule"): the keys
 * of a correlated optional leg mask the leg's scan of the correlated node, and the rows equal the
 * native plan's at one and several workers.
 */
@Timeout(300)
class CorrelatedKeyMasksTest {

  private static final int PERSONS = 400;
  private static final int MESSAGES = 20_000;
  private static final int TAGS = 50;

  private static final InMemoryStorage STORAGE = storage();
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("CorrelatedKeyMasks")).sequence();

  /**
   * Message {@code m} has tag {@code m % TAGS}, creator {@code m % PERSONS}, likes from persons
   * {@code (m * 7 + k) % PERSONS} for {@code k < m % 4}, and replies {@code m + 1} and {@code m +
   * 2} when {@code m % 5 == 0}. Person {@code i} knows persons {@code i + 1} and {@code i + 3}.
   */
  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node("Person", "id", property("id", LogicalTypeId.INT64))
            .node("Message", "id", property("id", LogicalTypeId.INT64))
            .node("Tag", "id", property("id", LogicalTypeId.INT64))
            .rel("hasTag", "Message", "Tag")
            .rel("hasCreator", "Message", "Person")
            .rel("likes", "Person", "Message")
            .rel("replyOf", "Message", "Message")
            .rel("knows", "Person", "Person");
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", ids(PERSONS))
            .column("Message", "id", ids(MESSAGES))
            .column("Tag", "id", ids(TAGS));
    for (int m = 0; m < MESSAGES; m++) {
      tables.edge("hasTag", m, m % TAGS);
      tables.edge("hasCreator", m, m % PERSONS);
      for (int k = 0; k < m % 4; k++) {
        tables.edge("likes", (m * 7 + k) % PERSONS, m);
      }
      if (m % 5 == 0) {
        for (int r = 1; r <= 2 && m + r < MESSAGES; r++) {
          tables.edge("replyOf", m + r, m);
        }
      }
    }
    for (int i = 0; i < PERSONS; i++) {
      tables.edge("knows", i, (i + 1) % PERSONS);
      tables.edge("knows", i, (i + 3) % PERSONS);
    }
    return InMemoryStorage.of(tables.build());
  }

  private static Object[] ids(int count) {
    Object[] values = new Object[count];
    for (int i = 0; i < count; i++) {
      values[i] = (long) i;
    }
    return values;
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

  private static long scanMasks(String explain) {
    return explain.lines().filter(line -> line.contains("targetType=SCAN_NODE")).count();
  }

  private static final String ACTIVE_POSTERS =
      "MATCH (t:Tag {id: 7})<-[:hasTag]-(m:Message)-[:hasCreator]->(p:Person)"
          + " OPTIONAL MATCH (m)<-[:likes]-(l:Person)"
          + " OPTIONAL MATCH (m)<-[:replyOf]-(c:Message)"
          + " WITH p, m, count(DISTINCT l) AS likes, count(DISTINCT c) AS replies"
          + " RETURN p.id, count(m) AS messages, sum(likes), sum(replies)";

  @Test
  void theKeysOfBothLegsMaskTheirScansAndTheRowsStayTheSame() {
    InMemoryQueries.Outcome nativePlan = run(ACTIVE_POSTERS, PassSequence.nativeOrder(), 1);
    List<List<Object>> expected = sorted(nativePlan.rows());
    assertFalse(expected.isEmpty());
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome ruled = run(ACTIVE_POSTERS, RULE, threads);
      String explain = ruled.plan().explain();
      assertTrue(
          scanMasks(explain) > scanMasks(nativePlan.plan().explain()),
          nativePlan.plan().explain() + "\n" + explain);
      assertEquals(expected, sorted(ruled.rows()), threads + " workers\n" + explain);
    }
  }

  @Test
  void theKeysOfATriangleLegMaskTheIntersectionsBuilds() {
    // The replies of message 40 are 41 and 42; their creators 41 and 42; the creator of 40 is 40,
    // who knows 41 but not 42.
    String query =
        "MATCH (m:Message {id: 40})<-[:replyOf]-(c:Message)-[:hasCreator]->(p:Person)"
            + " OPTIONAL MATCH (m)-[:hasCreator]->(a:Person)-[r:knows]-(p)"
            + " RETURN c.id, p.id, r IS NULL";
    InMemoryQueries.Outcome nativePlan = run(query, PassSequence.nativeOrder(), 1);
    List<List<Object>> expected = sorted(nativePlan.rows());
    assertEquals(List.of(List.of(41L, 41L, false), List.of(42L, 42L, true)), expected);
    String nativeExplain = nativePlan.plan().explain();
    assertTrue(nativeExplain.contains("INTERSECT"), nativeExplain);
    assertEquals(0, scanMasks(nativeExplain), nativeExplain);
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome ruled = run(query, RULE, threads);
      String explain = ruled.plan().explain();
      assertTrue(explain.contains("INTERSECT"), explain);
      assertEquals(2, scanMasks(explain), explain);
      assertEquals(expected, sorted(ruled.rows()), threads + " workers\n" + explain);
    }
  }

  @Test
  void aLegWithoutMatchesKeepsItsOuterRows() {
    String query =
        "MATCH (m:Message) WHERE m.id % 1000 = 3"
            + " OPTIONAL MATCH (m)<-[:replyOf]-(c:Message)"
            + " RETURN m.id, count(c)";
    List<List<Object>> expected = sorted(run(query, PassSequence.nativeOrder(), 1).rows());
    assertEquals(MESSAGES / 1000, expected.size());
    for (int threads : new int[] {1, 4}) {
      assertEquals(expected, sorted(run(query, RULE, threads).rows()));
    }
  }
}
