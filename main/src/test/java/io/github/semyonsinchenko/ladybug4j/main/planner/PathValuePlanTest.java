package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 114, design D4: a recursive extend whose value is used tracks its path and gets a
 * path-property probe with the build sides its values need; a length-only or unused path plans
 * exactly as before.
 */
class PathValuePlanTest {

  private static final CatalogSnapshot CATALOG =
      new TestCatalog()
          .node(
              "P",
              "id",
              property("id", LogicalTypeId.INT64),
              property("name", LogicalTypeId.STRING))
          .rel(
              "KNOWS",
              "P",
              "P",
              property("since", LogicalTypeId.DATE),
              property("w", LogicalTypeId.INT64))
          .build();

  private static LogicalPlan plan(String query) {
    BoundStatement bound =
        Binder.bind(
            BinderFixtures.parse(query),
            CATALOG,
            FunctionRegistry.builtIn(),
            TestConstants.evaluator());
    return Planner.plan(bound);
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
  void lengthOnlyAndUnusedPathsPlanNoProbe() {
    for (String query :
        List.of(
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN length(p)",
            "MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN b.id",
            "MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN count(*)")) {
      LogicalOperator root = plan(query).root();
      assertTrue(find(root, LogicalOperator.PathPropertyProbe.class).isEmpty(), query);
      for (LogicalOperator.RecursiveExtend extend :
          find(root, LogicalOperator.RecursiveExtend.class)) {
        assertFalse(extend.trackPath(), query);
      }
    }
  }

  @Test
  void aUsedPathPlansAProbeDirectlyAboveATrackingExtend() {
    LogicalPlan plan = plan("MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN p");
    List<LogicalOperator.PathPropertyProbe> probes =
        find(plan.root(), LogicalOperator.PathPropertyProbe.class);
    assertEquals(1, probes.size());
    LogicalOperator.PathPropertyProbe probe = probes.getFirst();
    LogicalOperator.RecursiveExtend extend =
        assertInstanceOf(LogicalOperator.RecursiveExtend.class, probe.child());
    assertTrue(extend.trackPath());
    assertTrue(extend.schema().inScope(extend.pathNodeIds()));
    assertTrue(extend.schema().inScope(extend.pathRelIds()));
    assertTrue(probe.schema().inScope(probe.rel()));
    String explain = plan.explain();
    assertTrue(explain.contains("PATH_PROPERTY_PROBE"), explain);
    assertTrue(explain.contains("TRACK_PATH"), explain);
    assertTrue(
        explain.indexOf("PATH_PROPERTY_PROBE") < explain.indexOf("RECURSIVE_EXTEND"), explain);
  }

  @Test
  void bothBuildSidesProjectExactlyTheValueProperties() {
    LogicalOperator.PathPropertyProbe probe =
        find(
                plan("MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN e").root(),
                LogicalOperator.PathPropertyProbe.class)
            .getFirst();
    LogicalOperator nodeBuild = probe.nodeBuild().orElseThrow();
    LogicalOperator.ScanNodeTable scan =
        assertInstanceOf(LogicalOperator.ScanNodeTable.class, nodeBuild);
    assertEquals(List.of("id", "name"), propertyNames(scan.properties()));
    LogicalOperator relBuild = probe.relBuild().orElseThrow();
    LogicalOperator.Extend extend = find(relBuild, LogicalOperator.Extend.class).getFirst();
    assertEquals(List.of("since", "w", "_ID"), propertyNames(extend.properties()));
  }

  @Test
  void propertyLessElementsPlanNoBuildSide() {
    LogicalOperator.PathPropertyProbe probe =
        find(
                plan("MATCH (a:P)-[e:KNOWS*1..2 (r, n | WHERE true | {}, {})]->(b:P)" + " RETURN e")
                    .root(),
                LogicalOperator.PathPropertyProbe.class)
            .getFirst();
    assertTrue(probe.nodeBuild().isEmpty());
    assertTrue(probe.relBuild().isEmpty());
    assertEquals(1, probe.children().size());
  }

  /**
   * The planner binds a recursive pattern at its left node, whichever side is filtered or already
   * bound, so the probe records an extend from the left and its elements need no reversal.
   */
  @Test
  void aRecursivePatternIsBoundAtItsLeftNode() {
    for (String query :
        List.of(
            "MATCH (b:P)<-[e:KNOWS*2..2]-(a:P) WHERE b.id = 0 RETURN rels(e)",
            "MATCH (b:P)<-[e:KNOWS*2..2]-(a:P) WHERE a.id = 0 RETURN rels(e)",
            "MATCH (a:P)-[e:KNOWS*2..2]->(b:P) WHERE b.id = 0 RETURN rels(e)",
            "MATCH (b:P {id: 0}), (a:P)-[e:KNOWS*2..2]->(b) RETURN rels(e)")) {
      LogicalOperator.PathPropertyProbe probe =
          find(plan(query).root(), LogicalOperator.PathPropertyProbe.class).getFirst();
      LogicalOperator.RecursiveExtend extend = (LogicalOperator.RecursiveExtend) probe.child();
      String left = query.startsWith("MATCH (b:P)<-") ? "b" : "a";
      assertTrue(extend.boundNode().uniqueName().endsWith("_" + left), query);
      assertEquals(probe.rel().leftNodeName(), extend.boundNode().uniqueName(), query);
      assertTrue(probe.extendFromLeft(), query);
    }
  }

  private static List<String> propertyNames(List<BoundExpression.PropertyExpression> properties) {
    List<String> out = new ArrayList<>();
    for (BoundExpression.PropertyExpression property : properties) {
      out.add(property.propertyName());
    }
    return out;
  }
}
