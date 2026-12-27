package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Three planner shapes that failed with internal errors on the SNB benchmark queries is3, bi11 and
 * ic10, over a small graph with expected values counted by hand: a primary-key lookup join that
 * fetches a property of an unlabeled node whose label pruning left one table; a predicate on a
 * property of a node carried through {@code WITH}, which native pulls up above the join with the
 * plan before; and a subquery under a {@code WITH} alias, which a later clause reads as a column
 * instead of planning it again.
 *
 * <p>Graph: Person {@code i} (offset {@code i}, 0..19) has id {@code i} and name {@code "p<i>"};
 * City 100 and 101; Tag 200..202 with names. Person {@code i} knows {@code i+1} and {@code i+2}
 * (mod 20), and person 0 also knows 3..9; lives in city {@code i % 2}; and likes tag {@code i % 3}
 * when {@code i % 3 == 0} (7 persons).
 */
class CarriedNodePlanningTest {

  private static final int PERSONS = 20;
  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .node("City", "id", property("id", LogicalTypeId.INT64))
            .node(
                "Tag",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .rel("KNOWS", "Person", "Person")
            .rel("LIVES_IN", "Person", "City")
            .rel("LIKES", "Person", "Tag")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[PERSONS];
    Object[] names = new Object[PERSONS];
    for (int i = 0; i < PERSONS; i++) {
      ids[i] = (long) i;
      names[i] = "p" + i;
    }
    builder.column("Person", "id", ids).column("Person", "name", names);
    builder.column("City", "id", 100L, 101L);
    builder.column("Tag", "id", 200L, 201L, 202L).column("Tag", "name", "t0", "t1", "t2");
    for (int i = 0; i < PERSONS; i++) {
      builder.edge("KNOWS", i, (i + 1) % PERSONS);
      builder.edge("KNOWS", i, (i + 2) % PERSONS);
      builder.edge("LIVES_IN", i, i % 2);
      if (i % 3 == 0) {
        builder.edge("LIKES", i, 0);
      }
    }
    for (int friend = 3; friend <= 9; friend++) {
      builder.edge("KNOWS", 0, friend);
    }
    return InMemoryStorage.of(builder.build());
  }

  private static List<String> rows(String query) {
    PhysicalPlan plan = InMemoryQueries.map(STORAGE, STATISTICS, query);
    List<String> rows = new ArrayList<>();
    for (List<Object> row :
        InMemoryQueries.execute(STORAGE, plan, ExecutionOptions.withThreads(1))) {
      rows.add(row.toString());
    }
    rows.sort(null);
    return rows;
  }

  private static int count(PhysicalPlan plan, PhysicalOperatorType type) {
    int count = 0;
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator != null && operator.type() == type) {
        count++;
      }
    }
    return count;
  }

  @Test
  void aLookupJoinFetchesAPropertyOfAnUnlabeledNodeFromItsPrunedTable() {
    // `friend` binds every node table; KNOWS prunes it to Person, but `friend.id` and
    // `friend.name` keep one entry per table bound before pruning (as native's do).
    String query = "MATCH (n:Person {id: 0})-[:KNOWS]->(friend) RETURN friend.id, friend.name";
    PhysicalPlan plan = InMemoryQueries.map(STORAGE, STATISTICS, query);
    assertEquals(1, count(plan, PhysicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP), plan.explain());
    List<String> expected = new ArrayList<>();
    for (int friend = 1; friend <= 9; friend++) {
      expected.add("[" + friend + ", p" + friend + "]");
    }
    expected.sort(null);
    assertEquals(expected, rows(query));
  }

  @Test
  void everyComparisonOnACarriedNodeIsAppliedAboveTheJoinWithThePlanBefore() {
    String prefix = "MATCH (b:Person) WITH b MATCH (b)-[:LIVES_IN]->(c:City) WHERE ";
    assertEquals(List.of("[5]"), rows(prefix + "b.id < 5 RETURN count(*)"));
    assertEquals(List.of("[5]"), rows(prefix + "b.id >= 15 RETURN count(*)"));
    assertEquals(List.of("[19]"), rows(prefix + "b.id <> 3 RETURN count(*)"));
    assertEquals(List.of("[1]"), rows(prefix + "b.id = 7 RETURN count(*)"));
    assertEquals(List.of("[2]"), rows(prefix + "b.id IN [1, 2, 30] RETURN count(*)"));
    // p1 and p10..p19.
    assertEquals(List.of("[11]"), rows(prefix + "b.name STARTS WITH 'p1' RETURN count(*)"));
    assertEquals(List.of("[20]"), rows(prefix + "b.id < c.id RETURN count(*)"));
    // Persons 0, 2 and 4 live in city 100.
    assertEquals(List.of("[3]"), rows(prefix + "c.id = 100 AND b.id < 6 RETURN count(*)"));
    assertEquals(
        List.of("[3, 101]", "[5, 101]"),
        rows(prefix + "b.id > 2 AND b.id < 6 AND c.id = 101 RETURN b.id, c.id"));
  }

  @Test
  void aSubqueryUnderAWithAliasIsReadAsAColumn() {
    assertEquals(
        List.of("[7]"),
        rows(
            "MATCH (p:Person) WITH p, CASE WHEN EXISTS { MATCH (p)-[:LIKES]->(:Tag) } THEN 1"
                + " ELSE 0 END AS c RETURN sum(c)"));
    // 2 friends per person, 7 more for person 0.
    assertEquals(
        List.of("[47]"),
        rows(
            "MATCH (p:Person) WITH p, COUNT { MATCH (p)-[:KNOWS]->(:Person) } AS k"
                + " RETURN sum(k)"));
    String aliased =
        "MATCH (p:Person) WITH p, EXISTS { MATCH (p)-[:LIKES]->(:Tag) } AS c RETURN count(c)";
    assertEquals(List.of("[20]"), rows(aliased));
    // Once `p` leaves the scope, the walk into `c` used to plan the EXISTS again, uncorrelated,
    // under a cross product whose result was discarded.
    PhysicalPlan plan = InMemoryQueries.map(STORAGE, STATISTICS, aliased);
    assertEquals(0, count(plan, PhysicalOperatorType.CROSS_PRODUCT), plan.explain());
    assertTrue(count(plan, PhysicalOperatorType.HASH_JOIN_PROBE) == 1, plan.explain());
  }
}
