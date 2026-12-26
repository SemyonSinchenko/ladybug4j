package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.PrimaryKeyIndex;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.ValueRange;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Optimizer "Interval predicates use no statistics": native stores placeholder statistics for
 * {@code INTERVAL}, so a comparison gets no pushed predicate and no range estimate, and the filter
 * applies it.
 */
class IntervalHintsTest {

  private static final CatalogSnapshot CATALOG = catalog();

  /**
   * The schema of the {@code interval-db} fixture ({@code tools/generate-node-scan-fixtures.py}),
   * built in code: seed table S, node table N with INTERVAL properties at the top level and nested,
   * and relationship table R with an INTERVAL property.
   */
  private static CatalogSnapshot catalog() {
    LogicalType interval = LogicalType.of(LogicalTypeId.INTERVAL);
    return new TestCatalog()
        .node("S", "id", property("id", LogicalTypeId.INT64), property("z", interval))
        .node(
            "N",
            "id",
            property("id", LogicalTypeId.INT64),
            property("i", interval),
            property("li", LogicalType.list(interval)),
            property("ai", LogicalType.array(interval, 2)),
            property(
                "si",
                LogicalType.struct(
                    List.of(
                        new LogicalType.StructField("a", interval),
                        new LogicalType.StructField("b", LogicalType.INT64)))),
            property("mi", LogicalType.map(LogicalType.STRING, interval)),
            property(
                "ui",
                LogicalType.union(
                    List.of(
                        new LogicalType.StructField("x", LogicalType.INT64),
                        new LogicalType.StructField("y", interval)))))
        .rel("R", "N", "N", property("i", interval))
        .build();
  }

  private static BoundStatement bind(String query) {
    return Binder.bind(
        Parser.parseQuery(query).getFirst(),
        CATALOG,
        FunctionRegistry.builtIn(),
        TestConstants.evaluator());
  }

  private static LogicalPlan optimize(String query) {
    return Optimizer.optimize(bind(query), Optional.empty(), TestStatistics.SNAPSHOT).plan();
  }

  private static <T extends LogicalOperator> List<T> all(LogicalOperator root, Class<T> type) {
    List<T> out = new ArrayList<>();
    collect(root, type, out);
    return out;
  }

  private static <T extends LogicalOperator> void collect(
      LogicalOperator operator, Class<T> type, List<T> out) {
    if (type.isInstance(operator)) {
      out.add(type.cast(operator));
    }
    for (LogicalOperator child : operator.children()) {
      collect(child, type, out);
    }
  }

  @Test
  void aRelationshipComparisonHasNoPushedPredicateAndStaysFiltered() {
    LogicalPlan plan =
        optimize("MATCH (a:N)-[t:R]->(b:N) WHERE t.i > interval('1 day') RETURN count(*)");
    for (Extend extend : all(plan.root(), Extend.class)) {
      assertEquals(List.of(), extend.pushedPredicates(), plan.explain());
    }
    List<Filter> filters = all(plan.root(), Filter.class);
    assertEquals(1, filters.size(), plan.explain());
    assertTrue(filters.getFirst().predicate().render().contains("t.i"), plan.explain());
  }

  @Test
  void aNodeComparisonHasNoPushedPredicateAndStaysFiltered() {
    for (String operator : List.of("=", "<>", "<", "<=", ">", ">=")) {
      LogicalPlan plan =
          optimize("MATCH (n:N) WHERE n.i " + operator + " interval('1 day') RETURN n.id");
      for (ScanNodeTable scan : all(plan.root(), ScanNodeTable.class)) {
        assertEquals(List.of(), scan.pushedPredicates(), plan.explain());
      }
      assertEquals(1, all(plan.root(), Filter.class).size(), plan.explain());
    }
  }

  @Test
  void aFilterEstimateUsesTheDefaultSelectivityAndNoPersistedRange() {
    CatalogEntry table = CATALOG.catalog().tableByName("N");
    int propertyId = -1;
    for (CatalogEntry.PropertyDefinition definition :
        ((CatalogEntry.NodeTablePayload) table.payload()).properties().definitions()) {
      if (definition.name().equals("i")) {
        propertyId = definition.propertyId();
      }
    }
    long id = table.oid().value();
    // Native's placeholder range would make the comparison look almost always true.
    PlannerStatistics statistics =
        new PlannerStatistics(
            TestStatistics.SNAPSHOT,
            Map.of(
                id,
                new NodeTableStatistics(
                    id,
                    1000,
                    Map.of(),
                    Map.of(propertyId, new ValueRange(0, 1.8446744073709552E19)),
                    PrimaryKeyIndex.of(IndexAccessMode.NATIVE),
                    StatisticsSource.NATIVE)),
            Map.of());
    BoundStatement statement = bind("MATCH (n:N) WHERE n.i >= interval('1 day') RETURN n.id");
    LogicalOperator root = Planner.plan(statement).root();
    CardinalityEstimator estimator =
        CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.FINAL);
    Filter filter = all(root, Filter.class).getFirst();
    assertEquals(100, estimator.filterCardinality(1000, filter.predicate()));
  }
}
