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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The opt-in rule {@code AggregateKeysByNodeId} (optimizer rules spec "Aggregate keys by node ID
 * rule"): where it fires its rows equal the default sequence's, and it leaves fixed-width keys,
 * distinct counts and floating sums over non-key properties alone.
 */
@Timeout(300)
class AggregateKeysByNodeIdTest {

  private static final int PEOPLE = 600;
  private static final int POSTS = 900;
  private static final int TAGS = 40;

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("AggregateKeysByNodeId")).sequence();

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING),
                property("age", LogicalTypeId.INT64))
            .node(
                "Post",
                "id",
                property("id", LogicalTypeId.INT64),
                property("score", LogicalTypeId.INT64),
                property("weight", LogicalTypeId.DOUBLE))
            .node("Tag", "name", property("name", LogicalTypeId.STRING))
            .rel("Likes", "Person", "Post")
            .rel("HasTag", "Post", "Tag");
    Object[] personIds = new Object[PEOPLE];
    Object[] names = new Object[PEOPLE];
    Object[] ages = new Object[PEOPLE];
    for (int person = 0; person < PEOPLE; person++) {
      personIds[person] = (long) person;
      // Names repeat across people, so a name is not a key of its node; some are null.
      names[person] = person % 31 == 0 ? null : "person name " + (person % 47);
      ages[person] = (long) (person % 13);
    }
    Object[] postIds = new Object[POSTS];
    Object[] scores = new Object[POSTS];
    Object[] weights = new Object[POSTS];
    for (int post = 0; post < POSTS; post++) {
      postIds[post] = (long) post;
      scores[post] = post % 11 == 0 ? null : (long) (post * 7919 % 1000 - 500);
      weights[post] = (post % 17) / 3.0;
    }
    Object[] tags = new Object[TAGS];
    for (int tag = 0; tag < TAGS; tag++) {
      tags[tag] = "tag " + tag;
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", personIds)
            .column("Person", "name", names)
            .column("Person", "age", ages)
            .column("Post", "id", postIds)
            .column("Post", "score", scores)
            .column("Post", "weight", weights)
            .column("Tag", "name", tags);
    for (int person = 0; person < PEOPLE; person++) {
      // Some people like nothing; the others like up to six posts.
      for (int like = 0; like < person % 7; like++) {
        tables.edge("Likes", person, (person * 37L + like * 101L) % POSTS);
      }
    }
    for (int post = 0; post < POSTS; post++) {
      for (int tag = 0; tag < post % 4; tag++) {
        tables.edge("HasTag", post, (post * 13L + tag * 7L) % TAGS);
      }
    }
    return InMemoryStorage.of(tables.build());
  }

  private static OptimizedPlan optimize(String query) {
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

  private static OptimizerTrace.Entry ruleEntry(OptimizedPlan optimized) {
    for (OptimizerTrace.Entry entry : optimized.trace().entries()) {
      if (entry.name().equals("AggregateKeysByNodeId")) {
        return entry;
      }
    }
    throw new AssertionError("the rule is not in the trace:\n" + optimized.trace().render());
  }

  private static List<String> joinOrderReasons(OptimizedPlan optimized) {
    for (OptimizerTrace.Entry entry : optimized.trace().entries()) {
      if (entry.name().equals("JoinOrder")) {
        return entry.reasons();
      }
    }
    throw new AssertionError("no join order in the trace:\n" + optimized.trace().render());
  }

  private static boolean withheld(OptimizedPlan optimized) {
    return joinOrderReasons(optimized).stream()
        .anyMatch(reason -> reason.startsWith("aggregate keys withheld from join order"));
  }

  private static List<List<Object>> rows(String query, PassSequence sequence, int threads) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    STORAGE,
                    STATISTICS,
                    query,
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults(),
                    sequence)
                .rows());
    rows.sort(Comparator.comparing(Object::toString));
    return rows;
  }

  private static void assertSameRows(String query) {
    for (int threads : new int[] {1, 4}) {
      List<List<Object>> expected = rows(query, PassSequence.nativeOrder(), threads);
      assertFalse(expected.isEmpty(), query);
      assertEquals(expected, rows(query, RULE, threads), query + " with " + threads + " workers");
    }
  }

  @Test
  void aNonKeyStringPropertyGroupsByTheNodeAndMergesItsAggregates() {
    String query =
        "MATCH (p:Person)-[:Likes]->(m:Post) RETURN p.name, count(*), count(m.score),"
            + " sum(m.score), min(m.score), max(m.id)";
    OptimizerTrace.Entry entry = ruleEntry(optimize(query));
    assertTrue(entry.changed(), entry::toString);
    assertTrue(
        entry.reasons().stream().anyMatch(reason -> reason.contains("grouped by the internal")),
        entry::toString);
    assertFalse(entry.reasons().toString().contains("primary keys"), entry::toString);
    assertSameRows(query);
  }

  @Test
  void aStringPrimaryKeyKeepsItsGroupsAndAnyAggregate() {
    String query =
        "MATCH (m:Post)-[:HasTag]->(t:Tag) RETURN t.name, count(DISTINCT m.score),"
            + " sum(m.weight), count(*)";
    OptimizerTrace.Entry entry = ruleEntry(optimize(query));
    assertTrue(entry.changed(), entry::toString);
    assertTrue(entry.reasons().toString().contains("primary keys"), entry::toString);
    List<List<Object>> expected = rows(query, PassSequence.nativeOrder(), 1);
    List<List<Object>> actual = rows(query, RULE, 1);
    assertEquals(expected.size(), actual.size());
    for (int row = 0; row < expected.size(); row++) {
      List<Object> want = expected.get(row);
      List<Object> got = actual.get(row);
      assertEquals(want.get(0), got.get(0));
      assertEquals(want.get(1), got.get(1));
      // The floating sum adds the same values in the same group, possibly in another order.
      assertEquals((Double) want.get(2), (Double) got.get(2), 1e-9);
      assertEquals(want.get(3), got.get(3));
    }
  }

  @Test
  void keysReadOnlyByTheAggregateAreWithheldFromJoinOrder() {
    List<String> withheld =
        List.of(
            "MATCH (p:Person)-[:Likes]->(m:Post) RETURN p.name, count(*), max(m.id)",
            // Two nodes, one key a primary key: the groups still need merging.
            "MATCH (p:Person)-[:Likes]->(m:Post)-[:HasTag]->(t:Tag) RETURN p.name, t.name,"
                + " count(*) AS n ORDER BY n DESC, p.name, t.name LIMIT 7",
            // The aggregate of a second part over a node bound there.
            "MATCH (p:Person)-[:Likes]->(m:Post) WITH m, count(*) AS likes"
                + " MATCH (m)-[:HasTag]->(t:Tag) RETURN t.name, count(*), min(likes)");
    for (String query : withheld) {
      OptimizedPlan optimized = optimize(query);
      assertTrue(withheld(optimized), () -> query + "\n" + optimized.trace().render());
      assertTrue(ruleEntry(optimized).changed(), query);
      assertSameRows(query);
    }
  }

  @Test
  void keysReadElsewhereStayInTheScans() {
    List<String> kept =
        List.of(
            // Filtered on the key.
            "MATCH (p:Person)-[:Likes]->(m:Post) WHERE p.name <> 'person name 3'"
                + " RETURN p.name, count(*)",
            // Projected again after the aggregate's part.
            "MATCH (p:Person)-[:Likes]->(m:Post) WITH p, count(*) AS n RETURN p.name, sum(n)",
            // An aggregate the rule cannot merge.
            "MATCH (p:Person)-[:Likes]->(m:Post) RETURN p.name, count(DISTINCT m.score)",
            // A key of an optional node may be null without its node.
            "MATCH (m:Post) OPTIONAL MATCH (p:Person)-[:Likes]->(m) RETURN p.name, count(*)");
    for (String query : kept) {
      OptimizedPlan optimized = optimize(query);
      assertFalse(withheld(optimized), () -> query + "\n" + optimized.trace().render());
      assertSameRows(query);
    }
  }

  @Test
  void otherKeysAndAggregatesAreLeftAlone() {
    List<String> untouched =
        List.of(
            // A fixed-width key.
            "MATCH (p:Person)-[:Likes]->(m:Post) RETURN p.age, count(*)",
            // A distinct count over a non-key property cannot be merged.
            "MATCH (p:Person)-[:Likes]->(m:Post) RETURN p.name, count(DISTINCT m.score)",
            // A floating sum would change its bits when re-associated.
            "MATCH (p:Person)-[:Likes]->(m:Post) RETURN p.name, sum(m.weight)");
    for (String query : untouched) {
      OptimizerTrace.Entry entry = ruleEntry(optimize(query));
      assertFalse(entry.changed(), () -> query + "\n" + entry);
    }
  }
}
