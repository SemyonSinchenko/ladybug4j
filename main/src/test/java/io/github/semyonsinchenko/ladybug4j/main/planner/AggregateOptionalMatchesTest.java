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
 * The opt-in rule {@code AggregateOptionalMatches} (optimizer rules spec "Aggregate optional
 * matches rule"): where it fires, the optional side is aggregated by the join keys below the left
 * join and the rows equal the default sequence's, people without a match included; it leaves
 * aggregates it cannot merge, and arguments that are not null exactly on null-extended rows, alone.
 */
@Timeout(300)
class AggregateOptionalMatchesTest {

  private static final int PEOPLE = 500;
  private static final int POSTS = 1_500;

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("AggregateOptionalMatches")).sequence();

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("age", LogicalTypeId.INT64))
            .node(
                "Post",
                "id",
                property("id", LogicalTypeId.INT64),
                property("score", LogicalTypeId.INT64),
                property("weight", LogicalTypeId.DOUBLE))
            .rel("Knows", "Person", "Person")
            .rel("HasCreator", "Post", "Person");
    Object[] personIds = new Object[PEOPLE];
    Object[] ages = new Object[PEOPLE];
    for (int person = 0; person < PEOPLE; person++) {
      personIds[person] = (long) person;
      ages[person] = person % 9 == 0 ? null : (long) (person % 17);
    }
    Object[] postIds = new Object[POSTS];
    Object[] scores = new Object[POSTS];
    Object[] weights = new Object[POSTS];
    for (int post = 0; post < POSTS; post++) {
      postIds[post] = (long) post;
      scores[post] = post % 7 == 0 ? null : (long) (post * 7919 % 1000 - 500);
      weights[post] = (post % 13) / 3.0;
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", personIds)
            .column("Person", "age", ages)
            .column("Post", "id", postIds)
            .column("Post", "score", scores)
            .column("Post", "weight", weights);
    for (int person = 0; person < PEOPLE; person++) {
      // Every fifth person knows nobody; the others know up to four people, some twice.
      if (person % 5 == 0) {
        continue;
      }
      for (int friend = 0; friend < person % 4 + 1; friend++) {
        tables.edge("Knows", person, (person * 31L + friend * 97L) % PEOPLE);
      }
      if (person % 11 == 0) {
        tables.edge("Knows", person, (person * 31L) % PEOPLE);
      }
    }
    for (int post = 0; post < POSTS; post++) {
      // Creators are skewed towards low ids; people above 400 create nothing.
      tables.edge("HasCreator", post, (long) (post * post % 401));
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
      if (entry.name().equals("AggregateOptionalMatches")) {
        return entry;
      }
    }
    throw new AssertionError("the rule is not in the trace:\n" + optimized.trace().render());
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

  private static void assertAggregatedFirst(String query) {
    OptimizedPlan optimized = optimize(query);
    OptimizerTrace.Entry entry = ruleEntry(optimized);
    assertTrue(entry.changed(), () -> query + "\n" + optimized.trace().render());
    assertTrue(
        entry.reasons().stream()
            .anyMatch(reason -> reason.contains("aggregated the optional side by")),
        entry::toString);
    assertSameRows(query);
  }

  @Test
  void messagesOfFriendsAreCountedPerPersonBeforeTheLeftJoin() {
    String query =
        "MATCH (p:Person) OPTIONAL MATCH (p)-[:Knows]-(:Person)<-[:HasCreator]-(m:Post)"
            + " WITH p, count(m) AS n RETURN n, count(*) AS persons";
    assertAggregatedFirst(query);
    // People who know nobody, and people whose friends post nothing, count zero.
    assertTrue(rows(query, RULE, 1).stream().anyMatch(row -> row.get(0).equals(0L)), query);
  }

  @Test
  void countsSumsMinimaAndMaximaMergeOverRepeatedOuterKeys() {
    assertAggregatedFirst(
        "MATCH (p:Person) OPTIONAL MATCH (p)<-[:HasCreator]-(m:Post)"
            + " RETURN p.age, count(*), count(m), count(m.score), sum(m.score), min(m.score),"
            + " max(m.id)");
    // Outer rows repeat the join key: each repeat joins the same partial row.
    assertAggregatedFirst(
        "MATCH (q:Person)-[:Knows]->(p:Person) OPTIONAL MATCH (p)<-[:HasCreator]-(m:Post)"
            + " RETURN q.id, count(m), sum(m.score)");
    // A filter on the optional side that reads the outer node.
    assertAggregatedFirst(
        "MATCH (a:Person) OPTIONAL MATCH (a)-[:Knows]-(:Person)-[:Knows]-(c:Person)"
            + " WHERE a <> c WITH a, count(c) AS paths"
            + " RETURN count(*), sum(paths), max(paths)");
  }

  @Test
  void aSecondOptionalMatchKeepsItsNullExtendedRows() {
    assertSameRows(
        "MATCH (p:Person) OPTIONAL MATCH (p)-[:Knows]->(f:Person)"
            + " OPTIONAL MATCH (f)<-[:HasCreator]-(m:Post) RETURN p.id, count(f), count(m)");
  }

  @Test
  void otherAggregatesAndArgumentsAreLeftAlone() {
    List<String> untouched =
        List.of(
            // A distinct count cannot be merged.
            "MATCH (p:Person) OPTIONAL MATCH (p)<-[:HasCreator]-(m:Post)"
                + " RETURN p.id, count(DISTINCT m.score)",
            // A floating sum would change its bits when re-associated.
            "MATCH (p:Person) OPTIONAL MATCH (p)<-[:HasCreator]-(m:Post)"
                + " RETURN p.id, sum(m.weight)",
            // An average has no merge.
            "MATCH (p:Person) OPTIONAL MATCH (p)<-[:HasCreator]-(m:Post)"
                + " RETURN p.id, avg(m.score)",
            // Not null on a null-extended row.
            "MATCH (p:Person) OPTIONAL MATCH (p)<-[:HasCreator]-(m:Post)"
                + " RETURN p.id, count(coalesce(m.score, 0))",
            // An outer value is not null on a null-extended row.
            "MATCH (p:Person) OPTIONAL MATCH (p)<-[:HasCreator]-(m:Post) RETURN p.id, count(p)",
            // Row counts alone already read the factorized lists' sizes.
            "MATCH (p:Person) OPTIONAL MATCH (p)<-[:HasCreator]-(m:Post) RETURN count(*)",
            "MATCH (p:Person) OPTIONAL MATCH (p)<-[:HasCreator]-(m:Post) RETURN p.id, count(*)",
            // A key of the optional side.
            "MATCH (p:Person) OPTIONAL MATCH (p)<-[:HasCreator]-(m:Post)"
                + " RETURN m.score, count(*)");
    for (String query : untouched) {
      OptimizerTrace.Entry entry = ruleEntry(optimize(query));
      assertFalse(entry.changed(), () -> query + "\n" + entry);
    }
  }
}
