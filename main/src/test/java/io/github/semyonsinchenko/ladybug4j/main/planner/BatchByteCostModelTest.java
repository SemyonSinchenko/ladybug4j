package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.BatchByteCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.CardinalityEstimator.Mode;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The batch-and-byte join-order cost profile of the opt-in rule {@code BatchAndByteJoinCost}
 * (optimizer rules spec "Batch and byte join cost rule"): extension, probe and build costs
 * evaluated by hand over fixed statistics, the rows estimates it reads, the semi-masked probe
 * share, a plan the profile changes while the default keeps native's, and equal rows under both.
 */
@Timeout(300)
class BatchByteCostModelTest {

  private static final PassSequence RULE =
      OptimizerRules.none().withOptIn("BatchAndByteJoinCost").sequence();

  private static PlannerStatistics statistics() {
    return new StatisticsBuilder()
        .node("Person", 1000, "firstName", 40, "gender", 2)
        .node("Tag", 300)
        .node("Comment", 5000)
        .node("Place", 50)
        .node("Post", 3000)
        .rel("knows", 5000, 900, 40, 800, 30)
        .rel("personIsLocatedIn", 1500, 1000, 1, 50, 60)
        .rel("hasInterest", 2000, 700, 9, 250, 30)
        .rel("commentHasCreator", 5000, 5000, 1, 900, 40)
        .rel("replyOfPost", 2000, 2000, 1, 1500, 6)
        .rel("postHasCreator", 3000, 3000, 1, 800, 20)
        .build();
  }

  private static CardinalityEstimator planning(BoundStatement statement) {
    return CardinalityEstimator.of(statement, statistics(), Mode.PLANNING);
  }

  private static <T extends LogicalOperator> T first(LogicalOperator root, Class<T> type) {
    if (type.isInstance(root)) {
      return type.cast(root);
    }
    for (LogicalOperator child : root.children()) {
      T found = first(child, type);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static double childNanos(BatchByteCostModel model, LogicalOperator operator) {
    double total = 0;
    for (LogicalOperator child : operator.children()) {
      total += model.nanos(child);
    }
    return total;
  }

  @Test
  void anExtensionCostsItsBatchesAndNeighbours() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person)-[:knows]->(q:Person) RETURN p.firstName");
    LogicalOperator root = Planner.plan(statement).root();
    CardinalityEstimator estimator = planning(statement);
    BatchByteCostModel model = new BatchByteCostModel(estimator);
    Extend extend = first(root, Extend.class);
    // Planning keeps the input cardinality; the rows estimate multiplies the rate 5000 / 1000.
    assertEquals(1000, estimator.cardinality(extend));
    assertEquals(5000, estimator.rows(extend));
    // Degree 5 packs two bound persons per batch: 1000 / 2 + ceil(5000 / 2048) = 503 batches,
    // 605 ns each, plus 31 ns per neighbour read and per neighbour emitted.
    assertEquals(605 * 503 + 31 * 2 * 5000, model.nanos(extend) - childNanos(model, extend), 1e-6);
    assertEquals(614_315, model.cost(root));
  }

  @Test
  void aHashJoinCostsProbeBatchesMatchesPayloadAndTableBytes() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person) RETURN p.firstName, q.firstName");
    LogicalPlan plan = Planner.plan(statement);
    assertEquals("HJ(q._ID){E(q)S(p)}{S(q)}", plan.encodeJoin());
    BatchByteCostModel model = new BatchByteCostModel(planning(statement));
    HashJoin join = first(plan.root(), HashJoin.class);
    // Build: 1000 persons, each entry 48 bytes of overhead, a 16-byte key and q.firstName as a
    // 24-byte variable-width value, at 2.5 ns per byte.
    double build = 2.5 * 1000 * (48 + 16 + 24);
    // Probe: q's unflat group of 5 is one vector per person (1000), but the payload makes one
    // batch per match (5000); 41 ns per key, per match and per eight payload bytes (3 per match).
    double probe = 423 * 5000 + 41 * (5000 + 5000 + 5000 * 3);
    assertEquals(build + probe, model.nanos(join) - childNanos(model, join), 1e-6);
  }

  @Test
  void aSemiMaskedProbeCostsTheBuildShareOfItsScan() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)-[:knows]->(q:Person)"
                + "<-[:postHasCreator]-(m:Post) WHERE p.firstName = \"A\" RETURN count(*)");
    String masked = "HJ(p._ID){HJ(q._ID){E(q)E(c)S(p)}{E(m)S(q)}}{Filter()S(p)}";
    HashJoin join = null;
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
      if (new LogicalPlan(plan, statement.statementResult()).encodeJoin().equals(masked)) {
        join = (HashJoin) plan;
      }
    }
    assertTrue(join != null, "the enumerator offers " + masked);
    BatchByteCostModel model = new BatchByteCostModel(planning(statement));
    // The filtered build keeps 1000 / 40 = 25 persons; the probe pipeline scans persons, so a
    // semi mask keeps 25 / 1000 of it. Its key, vector and match tuples are 5000, 5000 and 125
    // before the mask (comment group of 5 and post group of 3 unflat), the payload p.firstName.
    double share = 25 / 1000.0;
    double probe = 423 * (share * 5000) + 41 * (share * 5000 + 125 + 125 * 3);
    double build = 2.5 * 25 * (48 + 16 + 24);
    assertEquals(
        probe + build + model.nanos(join.build()) + share * model.nanos(join.probe()),
        model.nanos(join),
        1e-6);
  }

  @Test
  void rowsEstimatesTakeInequalityAndNotNullShares() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person) WHERE p.gender <> \"x\" AND p.firstName IS NOT NULL"
                + " RETURN p.firstName");
    CardinalityEstimator estimator = planning(statement);
    Filter filter = first(Planner.plan(statement).root(), Filter.class);
    // Native: 0.1 for the inequality and for IS NOT NULL. Rows: 1 - 1/2 and 0.9.
    assertEquals(1000 / 2 * 9 / 10, estimator.rows(filter));
  }

  @Test
  void theProfileChangesACyclePlanAndTheDefaultKeepsNatives() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (t:Tag)<-[:hasInterest]-(p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t)"
                + " RETURN count(*)");
    OptimizedPlan defaults =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT);
    OptimizedPlan ruled =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, RULE);
    assertEquals("I(q._ID){E(p)S(t)}{E(q)S(p)}{E(q)S(t)}", defaults.plan().encodeJoin());
    assertEquals("HJ(q._ID,t._ID){E(t)E(q)S(p)}{E(q)S(t)}", ruled.plan().encodeJoin());
    assertTrue(
        ruled.trace().toString().contains("join order costed by estimated batches and bytes"),
        ruled.trace().toString());
  }

  @Test
  void bothProfilesReturnTheSameRows() {
    InMemoryStorage storage = storage();
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    for (String query :
        List.of(
            "MATCH (t:Tag)<-[:hasInterest]-(p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t)"
                + " RETURN count(*)",
            "MATCH (p:Person)-[:knows]->(q:Person)-[:knows]->(r:Person)"
                + " WHERE p.age <> 3 RETURN r.id, count(*)",
            "MATCH (p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t:Tag)"
                + " WHERE p.id = 5 RETURN t.id, count(*)")) {
      List<List<Object>> expected = rows(storage, statistics, query, PassSequence.nativeOrder());
      assertNotEquals(List.of(), expected, query);
      assertEquals(expected, rows(storage, statistics, query, RULE), query);
    }
  }

  private static List<List<Object>> rows(
      InMemoryStorage storage, PlannerStatistics statistics, String query, PassSequence sequence) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    storage,
                    statistics,
                    query,
                    ExecutionOptions.withThreads(2),
                    CodegenOptions.defaults(),
                    sequence)
                .rows());
    rows.sort(Comparator.comparing(Object::toString));
    return rows;
  }

  /**
   * 400 persons of age {@code p % 7}; person {@code p} knows {@code p + 1}, {@code p + 3} and
   * {@code 2p mod 400}; person {@code p} is interested in tags {@code p % 30} and {@code p % 11}.
   */
  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("age", LogicalTypeId.INT64))
            .node("Tag", "id", property("id", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person")
            .rel("hasInterest", "Person", "Tag");
    int persons = 400;
    int tags = 30;
    Object[] ids = new Object[persons];
    Object[] ages = new Object[persons];
    for (int p = 0; p < persons; p++) {
      ids[p] = (long) p;
      ages[p] = (long) (p % 7);
    }
    Object[] tagIds = new Object[tags];
    for (int t = 0; t < tags; t++) {
      tagIds[t] = (long) t;
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", ids)
            .column("Person", "age", ages)
            .column("Tag", "id", tagIds);
    for (int p = 0; p < persons; p++) {
      tables.edge("knows", p, (p + 1) % persons);
      tables.edge("knows", p, (p + 3) % persons);
      tables.edge("knows", p, 2 * p % persons);
      tables.edge("hasInterest", p, p % tags);
      tables.edge("hasInterest", p, p % 11);
    }
    return InMemoryStorage.of(tables.build());
  }
}
