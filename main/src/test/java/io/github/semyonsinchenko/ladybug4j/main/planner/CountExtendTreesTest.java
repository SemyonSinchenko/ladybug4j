package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerTrace;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The opt-in rule {@code CountExtendTrees} (optimizer rules spec "Count extend trees rule"): a
 * keyless {@code COUNT(*)} over a tree of extensions is counted per node offset and equals the
 * enumerated count, with deleted edges, multi-edges, empty lists and an inner node below the root,
 * at one and several workers; linear chains and filtered trees are left to the default sequence.
 */
@Timeout(300)
class CountExtendTreesTest {

  private static final int MESSAGES = 3_000;
  private static final int PEOPLE = 400;
  private static final int TAGS = 30;

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("CountExtendTrees")).sequence();

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node("Message", "id", property("id", LogicalTypeId.INT64))
            .node("Person", "id", property("id", LogicalTypeId.INT64))
            .node("Tag", "id", property("id", LogicalTypeId.INT64))
            .rel("HasTag", "Message", "Tag")
            .rel("HasCreator", "Message", "Person")
            .rel("Likes", "Person", "Message")
            .rel("ReplyOf", "Message", "Message");
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Message", "id", ids(MESSAGES))
            .column("Person", "id", ids(PEOPLE))
            .column("Tag", "id", ids(TAGS));
    int tagEdges = 0;
    for (int message = 0; message < MESSAGES; message++) {
      tables.edge("HasCreator", message, (message * 7L) % PEOPLE);
      // Some messages have no tags; message 5 has the same tag twice (a multi-edge).
      for (int tag = 0; tag < message % 4; tag++) {
        tables.edge("HasTag", message, (message * 11L + tag * 5L) % TAGS);
        tagEdges++;
      }
      if (message == 5) {
        tables.edge("HasTag", message, 3);
        tables.edge("HasTag", message, 3);
        tagEdges += 2;
      }
      if (message > 0 && message % 3 != 0) {
        tables.edge("ReplyOf", message, Math.max(0, message - 1 - message % 5));
      }
    }
    for (int person = 0; person < PEOPLE; person++) {
      for (int like = 0; like < person % 9; like++) {
        tables.edge("Likes", person, (person * 31L + like * 97L) % MESSAGES);
      }
    }
    // Deleted edges are invisible to every count.
    tables.deletedEdges("HasTag", 1, 2, 40, tagEdges - 1);
    tables.deletedEdges("Likes", 0, 7);
    return InMemoryStorage.of(tables.build());
  }

  private static Object[] ids(int rows) {
    Object[] ids = new Object[rows];
    for (int row = 0; row < rows; row++) {
      ids[row] = (long) row;
    }
    return ids;
  }

  private static OptimizedPlan optimized(String query) {
    BoundStatement bound =
        Binder.bind(
            Parser.parseQuery(query).getFirst(),
            STORAGE.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator(),
            ParameterValues.empty(),
            "UTC");
    return Optimizer.optimize(
        bound, Planner.plan(bound), Optional.of(STATISTICS), STATISTICS.snapshotId(), RULE);
  }

  private static OptimizerTrace.Entry ruleEntry(String query) {
    OptimizedPlan optimized = optimized(query);
    for (OptimizerTrace.Entry entry : optimized.trace().entries()) {
      if (entry.name().equals("CountExtendTrees")) {
        return entry;
      }
    }
    throw new AssertionError("the rule is not in the trace:\n" + optimized.trace().render());
  }

  private static List<List<Object>> rows(String query, PassSequence sequence, int threads) {
    return InMemoryQueries.execute(
            STORAGE,
            STATISTICS,
            query,
            ExecutionOptions.withThreads(threads),
            CodegenOptions.defaults(),
            sequence)
        .rows();
  }

  private static void assertCountedAsEnumerated(String query) {
    OptimizerTrace.Entry entry = ruleEntry(query);
    assertTrue(
        entry.changed(), () -> query + "\n" + entry + "\n" + optimized(query).plan().explain());
    assertTrue(
        entry.reasons().toString().contains("COUNT_EXTEND_CHAIN of a tree"), entry::toString);
    List<List<Object>> expected = rows(query, PassSequence.nativeOrder(), 1);
    assertTrue((Long) expected.getFirst().getFirst() > 0, query);
    for (int threads : new int[] {1, 4}) {
      assertEquals(expected, rows(query, RULE, threads), query + " with " + threads + " workers");
    }
  }

  @Test
  void aStarIsCountedFromItsCentre() {
    assertCountedAsEnumerated(
        "MATCH (:Tag)<-[:HasTag]-(m:Message)-[:HasCreator]->(c:Person),"
            + " (m)<-[:Likes]-(l:Person), (m)<-[:ReplyOf]-(r:Message) RETURN count(*)");
    assertCountedAsEnumerated(
        "MATCH (t:Tag)<-[:HasTag]-(m:Message)-[:HasCreator]->(c:Person), (m)<-[:Likes]-(l:Person)"
            + " RETURN count(*)");
  }

  @Test
  void anInnerNodeMultipliesItsOwnHops() {
    // The liker l has a hop of its own, so the hop into l sums l's products, not its degree.
    assertCountedAsEnumerated(
        "MATCH (:Tag)<-[:HasTag]-(m:Message)-[:HasCreator]->(:Person), (m)<-[:Likes]-(l:Person),"
            + " (l)<-[:HasCreator]-(w:Message), (w)-[:HasTag]->(:Tag) RETURN count(*)");
    // Two inner children of the root: the second multiplies its sums into the root's product.
    assertCountedAsEnumerated(
        "MATCH (:Tag)<-[:HasTag]-(m:Message)-[:HasCreator]->(c:Person), (m)<-[:Likes]-(l:Person),"
            + " (l)<-[:HasCreator]-(:Message), (c)<-[:HasCreator]-(:Message) RETURN count(*)");
  }

  @Test
  void oneRelationshipOptionalMatchesCountAtLeastOneRow() {
    // LSQB q7's shape: messages without likes or replies still count once per required row.
    assertCountedAsEnumerated(
        "MATCH (:Tag)<-[:HasTag]-(m:Message)-[:HasCreator]->(c:Person)"
            + " OPTIONAL MATCH (m)<-[:Likes]-(l:Person)"
            + " OPTIONAL MATCH (m)<-[:ReplyOf]-(r:Message) RETURN count(*)");
  }

  @Test
  void longerOrFilteredOptionalMatchesAreLeftAlone() {
    List<String> untouched =
        List.of(
            "MATCH (:Tag)<-[:HasTag]-(m:Message)-[:HasCreator]->(c:Person)"
                + " OPTIONAL MATCH (m)<-[:Likes]-(l:Person)<-[:HasCreator]-(:Message)"
                + " RETURN count(*)",
            "MATCH (:Tag)<-[:HasTag]-(m:Message)-[:HasCreator]->(c:Person)"
                + " OPTIONAL MATCH (m)<-[:Likes]-(l:Person) WHERE l.id > 10 RETURN count(*)");
    for (String query : untouched) {
      OptimizerTrace.Entry entry = ruleEntry(query);
      assertFalse(entry.changed(), () -> query + "\n" + entry);
      for (int threads : new int[] {1, 4}) {
        assertEquals(rows(query, PassSequence.nativeOrder(), threads), rows(query, RULE, threads));
      }
    }
  }

  @Test
  void chainsAndFilteredTreesAreLeftAlone() {
    List<String> untouched =
        List.of(
            "MATCH (:Tag)<-[:HasTag]-(m:Message)-[:HasCreator]->(:Person) RETURN count(*)",
            "MATCH (t:Tag)<-[:HasTag]-(m:Message)-[:HasCreator]->(:Person), (m)<-[:Likes]-(:Person)"
                + " WHERE t.id > 3 RETURN count(*)",
            "MATCH (:Tag)<-[:HasTag]-(m:Message)-[:HasCreator]->(c:Person), (m)<-[:Likes]-(:Person)"
                + " RETURN c.id, count(*)");
    for (String query : untouched) {
      OptimizerTrace.Entry entry = ruleEntry(query);
      assertFalse(entry.changed(), () -> query + "\n" + entry);
    }
  }
}
