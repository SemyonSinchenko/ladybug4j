package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Change 113, design D3 and D5: a whole value makes its binding operator produce every child, and a
 * value key of DISTINCT or an aggregate becomes a payload of its internal-ID key.
 */
class GraphValuePlanTest {

  private static final CatalogSnapshot CATALOG =
      new TestCatalog()
          .node(
              "P",
              "id",
              property("id", LogicalTypeId.INT64),
              property("name", LogicalTypeId.STRING),
              property("score", LogicalTypeId.INT32))
          .rel(
              "KNOWS",
              "P",
              "P",
              property("since", LogicalTypeId.DATE),
              property("w", LogicalTypeId.INT64))
          .build();

  private static LogicalOperator plan(String query) {
    BoundStatement bound =
        Binder.bind(
            BinderFixtures.parse(query),
            CATALOG,
            FunctionRegistry.builtIn(),
            TestConstants.evaluator());
    return Planner.plan(bound).root();
  }

  private static <T extends LogicalOperator> List<T> find(LogicalOperator root, Class<T> type) {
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

  private static List<String> names(List<? extends BoundExpression> expressions) {
    List<String> out = new ArrayList<>();
    for (BoundExpression expression : expressions) {
      out.add(expression.render());
    }
    return out;
  }

  @Test
  void aNodeValueScansEveryProperty() {
    LogicalOperator.ScanNodeTable scan =
        find(plan("MATCH (n:P) RETURN n"), LogicalOperator.ScanNodeTable.class).getFirst();
    assertEquals(List.of("n.id", "n.name", "n.score"), names(scan.properties()));
    assertEquals("n._ID", scan.node().internalId().render());
    assertTrue(scan.schema().inScope(scan.node().internalId()), scan.schema().toString());
    LogicalOperator.Projection projection =
        find(plan("MATCH (n:P) RETURN n"), LogicalOperator.Projection.class).getFirst();
    BoundExpression value = projection.expressions().getFirst();
    assertInstanceOf(BoundExpression.NodeExpression.class, value);
    assertEquals(List.of("n"), names(projection.expressions()));
  }

  @Test
  void aPropertyReadDirectlyAndInsideAValueIsScannedOnce() {
    LogicalOperator.ScanNodeTable scan =
        find(plan("MATCH (n:P) RETURN n.name, n AS m"), LogicalOperator.ScanNodeTable.class)
            .getFirst();
    assertEquals(List.of("n.name", "n.id", "n.score"), names(scan.properties()));
  }

  @Test
  void aRelationshipPropertyReadDirectlyAndInsideAValueIsExtendedOnce() {
    LogicalOperator.Extend extend =
        find(plan("MATCH (a:P)-[r:KNOWS]->(b:P) RETURN r.w, r"), LogicalOperator.Extend.class)
            .getFirst();
    assertEquals(List.of("r.w", "r._ID", "r.since"), names(extend.properties()));
  }

  @Test
  void aRelationshipValueExtendsWithItsIdAndPropertiesOnly() {
    LogicalOperator root = plan("MATCH (a:P)-[r:KNOWS]->(b:P) RETURN r");
    LogicalOperator.Extend extend = find(root, LogicalOperator.Extend.class).getFirst();
    assertEquals(List.of("r._ID", "r.since", "r.w"), names(extend.properties()));
    assertEquals("b._ID", extend.nbrNode().internalId().render());
    assertTrue(extend.schema().inScope(extend.nbrNode().internalId()), extend.schema().toString());
    for (LogicalOperator.ScanNodeTable scan : find(root, LogicalOperator.ScanNodeTable.class)) {
      assertEquals(List.of(), scan.properties(), scan.node().render());
    }
  }

  @Test
  void distinctKeysOnTheInternalIdAndCarriesTheValue() {
    LogicalOperator.Distinct distinct =
        find(plan("MATCH (a:P)-[:KNOWS]->(b:P) RETURN DISTINCT b"), LogicalOperator.Distinct.class)
            .getFirst();
    assertEquals(List.of("b._ID"), names(distinct.keys()));
    assertEquals(List.of("b"), names(distinct.payloads()));
    assertEquals("b._ID, Payload [b, ]", distinct.printExpressions());
  }

  /**
   * Logical-query scenario "Distinct over a value" through EXPLAIN: the planner's and the
   * optimizer's explain text show the distinct key {@code b._ID} and the payload {@code b}, and the
   * aggregate's in the same payload form.
   */
  @Test
  void explainShowsTheKeyAndThePayload() {
    for (String explain :
        List.of(
            explain("MATCH (a:P)-[:KNOWS]->(b:P) RETURN DISTINCT b", false),
            explain("MATCH (a:P)-[:KNOWS]->(b:P) RETURN DISTINCT b", true))) {
      assertTrue(explain.contains("DISTINCT[b._ID, Payload [b, ]]"), explain);
    }
    for (String explain :
        List.of(
            explain("MATCH (a:P)-[:KNOWS]->(b:P) RETURN b, count(*)", false),
            explain("MATCH (a:P)-[:KNOWS]->(b:P) RETURN b, count(*)", true))) {
      assertTrue(
          explain.contains("AGGREGATE[Group By [b._ID, ], Payload [b, ], Aggregate ["), explain);
    }
  }

  private static String explain(String query, boolean optimized) {
    BoundStatement bound =
        Binder.bind(
            BinderFixtures.parse(query),
            CATALOG,
            FunctionRegistry.builtIn(),
            TestConstants.evaluator());
    if (!optimized) {
      return Planner.plan(bound).explain();
    }
    return Optimizer.optimize(bound, Optional.empty(), 0).plan().explain();
  }

  @Test
  void groupingByAValueKeysOnTheInternalIdOnly() {
    LogicalOperator.Aggregate aggregate =
        find(
                plan("MATCH (a:P)-[:KNOWS]->(b:P) RETURN b, count(*)"),
                LogicalOperator.Aggregate.class)
            .getFirst();
    assertEquals(List.of("b._ID"), names(aggregate.keys()));
    assertEquals(List.of("b"), names(aggregate.payloads()));
    assertEquals(1, aggregate.aggregates().size());
    assertTrue(
        aggregate.printExpressions().startsWith("Group By [b._ID, ], Payload [b, ], Aggregate ["),
        aggregate.printExpressions());
  }

  @Test
  void plainKeysStayKeysWithoutPayloads() {
    LogicalOperator.Aggregate aggregate =
        find(
                plan("MATCH (a:P)-[:KNOWS]->(b:P) RETURN b.name, count(*)"),
                LogicalOperator.Aggregate.class)
            .getFirst();
    assertEquals(List.of("b.name"), names(aggregate.keys()));
    assertEquals(List.of(), aggregate.payloads());
    assertTrue(!aggregate.printExpressions().contains("Payload"), aggregate.printExpressions());
  }
}
