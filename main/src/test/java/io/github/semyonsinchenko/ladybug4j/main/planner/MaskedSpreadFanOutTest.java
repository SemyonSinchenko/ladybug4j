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
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The opt-in rule {@code SpreadFanOut} on one-seed chains that a join's semi masks may target
 * (optimizer rules spec "Spread fan-out rule"): the LDBC-shaped ic12 chain, whose tag-class mask
 * targets its fifth hop, is cut after its first hop like an unmasked chain; every mask keeps its
 * target, now in the pipeline that scans the spread rows, scheduled after the masker's pipeline;
 * the rows equal the native plan's at one, three and eight workers. A first hop that a mask could
 * target keeps the plan.
 */
@Timeout(300)
class MaskedSpreadFanOutTest {

  private static final int PERSONS = 3000;
  private static final int COMMENTS = 30000;
  private static final int POSTS = 4000;
  private static final int TAGS = 60;
  private static final int CLASSES = 6;
  private static final int HUB = 5;

  /**
   * Person {@code p} knows {@code p + 1} when {@code p % 3 != 0}; the hub person 5 also knows
   * persons 100 to 399; comment {@code c} has creator {@code c * c % 3000} and replies to post
   * {@code 7c % 4000}; post {@code m} has tags {@code m % 60} and {@code (11m + 3) % 60}; tag
   * {@code t} has class {@code t % 6}, named {@code C0} to {@code C5}.
   */
  private static final InMemoryStorage STORAGE = storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE = OptimizerRules.only(List.of("SpreadFanOut")).sequence();
  private static final int[] WORKERS = {1, 3, 8};

  /** LDBC-shaped ic12 over the in-memory graph. */
  static final String IC12 =
      "MATCH (p:Person {id: 5})-[:knows]-(f:Person)<-[:hasCreator]-(c:Comment)"
          + "-[:replyOf]->(m:Post)-[:hasTag]->(t:Tag)-[:hasType]->(tc:TagClass)"
          + " WHERE tc.name = 'C2'"
          + " RETURN f.id, count(DISTINCT c) AS replies ORDER BY replies DESC, f.id LIMIT 20";

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node("Person", "id", property("id", LogicalTypeId.INT64))
            .node("Comment", "id", property("id", LogicalTypeId.INT64))
            .node("Post", "id", property("id", LogicalTypeId.INT64))
            .node("Tag", "id", property("id", LogicalTypeId.INT64))
            .node(
                "TagClass",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .rel("knows", "Person", "Person")
            .rel("hasCreator", "Comment", "Person")
            .rel("replyOf", "Comment", "Post")
            .rel("hasTag", "Post", "Tag")
            .rel("hasType", "Tag", "TagClass");
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", ids(PERSONS, 0))
            .column("Comment", "id", ids(COMMENTS, 100000))
            .column("Post", "id", ids(POSTS, 200000))
            .column("Tag", "id", ids(TAGS, 300000))
            .column("TagClass", "id", ids(CLASSES, 400000))
            .column("TagClass", "name", names());
    for (int p = 0; p < PERSONS; p++) {
      if (p % 3 != 0 && p + 1 < PERSONS) {
        tables.edge("knows", p, p + 1);
      }
    }
    for (int f = 100; f < 400; f++) {
      tables.edge("knows", HUB, f);
    }
    for (int c = 0; c < COMMENTS; c++) {
      tables.edge("hasCreator", c, (int) ((long) c * c % PERSONS));
      tables.edge("replyOf", c, (c * 7) % POSTS);
    }
    for (int m = 0; m < POSTS; m++) {
      tables.edge("hasTag", m, m % TAGS);
      tables.edge("hasTag", m, (m * 11 + 3) % TAGS);
    }
    for (int t = 0; t < TAGS; t++) {
      tables.edge("hasType", t, t % CLASSES);
    }
    return InMemoryStorage.of(tables.build());
  }

  private static Object[] ids(int count, long base) {
    Object[] values = new Object[count];
    for (int i = 0; i < count; i++) {
      values[i] = base + i;
    }
    return values;
  }

  private static Object[] names() {
    Object[] values = new Object[CLASSES];
    for (int i = 0; i < CLASSES; i++) {
      values[i] = "C" + i;
    }
    return values;
  }

  private static InMemoryQueries.Outcome run(String query, PassSequence sequence, int threads) {
    return InMemoryQueries.execute(
        STORAGE,
        STATISTICS,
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

  /**
   * Runs {@code query} natively at one worker and under the rule at one, three and eight workers,
   * compares the rows (in order when {@code ordered}) and whether a hop is accumulated to spread
   * its rows ({@code spread}); returns the rule's plan at eight workers.
   */
  private static String assertSameRows(String query, boolean spread, boolean ordered) {
    InMemoryQueries.Outcome nativePlan = run(query, PassSequence.nativeOrder(), 1);
    assertFalse(nativePlan.plan().explain().contains("spread rows"));
    assertFalse(nativePlan.rows().isEmpty(), nativePlan.plan().explain());
    List<List<Object>> expected = ordered ? nativePlan.rows() : sorted(nativePlan.rows());
    String explain = "";
    for (int threads : WORKERS) {
      InMemoryQueries.Outcome ruled = run(query, RULE, threads);
      explain = ruled.plan().explain();
      assertEquals(spread, explain.contains("spread rows"), explain);
      List<List<Object>> rows = ordered ? ruled.rows() : sorted(ruled.rows());
      assertEquals(expected, rows, query + " at " + threads + " workers\n" + explain);
    }
    return explain;
  }

  @Test
  void theIc12ChainIsSpreadUnderItsTagClassMask() {
    String explain = assertSameRows(IC12, true, true);
    assertSameRows(
        "MATCH (p:Person {id: 5})-[:knows]-(f:Person)<-[:hasCreator]-(c:Comment)"
            + "-[:replyOf]->(m:Post)-[:hasTag]->(t:Tag)-[:hasType]->(tc:TagClass)"
            + " WHERE tc.name = 'C2' RETURN f.id, c.id, t.id",
        true,
        false);
    assertSameRows(
        "MATCH (p:Person {id: 5})-[:knows]-(f:Person)<-[:hasCreator]-(c:Comment)"
            + "-[:replyOf]->(m:Post)-[:hasTag]->(t:Tag)-[:hasType]->(tc:TagClass)"
            + " WHERE tc.name = 'C4' RETURN count(*), count(DISTINCT m.id)",
        true,
        false);
    // The tag-class mask still targets the fifth hop, which now reads the spread rows in a
    // pipeline scheduled after the masker's.
    String masker = pipelineWith(explain, "SEMI_MASKER key=tc._ID");
    String target = pipelineWith(explain, "hasType:fwd");
    assertTrue(target.contains("spread rows"), explain);
    assertTrue(lineWith(target, "hasType:fwd").contains("maskedBy="), explain);
    assertTrue(dependsOn(target).contains(pipelineId(masker)), explain);
    String collector = pipelineWith(explain, "RESULT_COLLECTOR accumulate");
    assertTrue(collector.contains("PRIMARY_KEY_SCAN_NODE_TABLE"), explain);
    assertFalse(collector.contains("hasCreator"), explain);
  }

  @Test
  void aSecondSeedsChainIsSpreadAboveTheMaskedHop() {
    // The masks of these joins target the other seed's hop to p, above the cut.
    for (String query :
        new String[] {
          "MATCH (p:Person {id: 5})-[:knows]-(f:Person)<-[:hasCreator]-(c:Comment),"
              + " (x:Person {id: 150})-[:knows]-(f) RETURN count(*)",
          "MATCH (p:Person {id: 5})-[:knows]-(f:Person)<-[:hasCreator]-(c:Comment)"
              + "-[:replyOf]->(m:Post), (f)-[:knows]-(y:Person) WHERE y.id = 152"
              + " RETURN count(*)",
          "MATCH (p:Person {id: 5})-[:knows]-(f:Person)<-[:hasCreator]-(c:Comment)"
              + "-[:replyOf]->(m:Post), (f)<-[:hasCreator]-(c2:Comment) WHERE c2.id = 100011"
              + " RETURN count(*)"
        }) {
      String explain = assertSameRows(query, true, false);
      assertTrue(lineWith(explain, "SEMI_MASKER key=p._ID").contains("EXTEND_NBR_NODE"), explain);
    }
  }

  @Test
  void aFirstHopAMaskCouldTargetKeepsThePlan() {
    String explain =
        assertSameRows(
            "MATCH (p:Person {id: 5})-[:knows]-(f:Person)<-[:hasCreator]-(c:Comment)"
                + "-[:replyOf]->(m:Post) WHERE f.id = 152 RETURN count(*)",
            false,
            false);
    assertTrue(lineWith(explain, "knows:fwd").contains("maskedBy="), explain);
    // Grouping by f.id moves the second seed's build to a mask on f, which targets the first hop.
    explain =
        assertSameRows(
            "MATCH (p:Person {id: 5})-[:knows]-(f:Person)<-[:hasCreator]-(c:Comment)"
                + "-[:replyOf]->(m:Post), (f)<-[:hasCreator]-(c2:Comment) WHERE c2.id = 100011"
                + " RETURN f.id, count(*)",
            false,
            false);
    assertTrue(lineWith(explain, "knows:fwd").contains("maskedBy="), explain);
  }

  private static String pipelineWith(String explain, String part) {
    for (String pipeline : explain.split("\nPIPELINE ")) {
      if (pipeline.contains(part)) {
        return pipeline;
      }
    }
    throw new AssertionError("no pipeline with " + part + "\n" + explain);
  }

  private static String lineWith(String text, String part) {
    for (String line : text.split("\n")) {
      if (line.contains(part)) {
        return line;
      }
    }
    throw new AssertionError("no line with " + part + "\n" + text);
  }

  private static String pipelineId(String pipeline) {
    return pipeline.substring(0, pipeline.indexOf(' '));
  }

  private static List<String> dependsOn(String pipeline) {
    String first = pipeline.substring(0, pipeline.indexOf('\n'));
    String list = first.substring(first.indexOf("dependsOn=[") + 11, first.indexOf(']'));
    return list.isBlank() ? List.of() : List.of(list.split(",\\s*"));
  }
}
