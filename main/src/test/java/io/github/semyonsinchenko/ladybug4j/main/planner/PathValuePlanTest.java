package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A recursive extend whose value is used tracks its path and gets a path-property probe with the
 * build sides its values need; a length-only or unused path plans exactly as before.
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
            "MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN count(*)",
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WITH * RETURN length(p)",
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WITH p, b RETURN length(p), b.id",
            "MATCH (a:P)-[e:KNOWS*1..2]->(b:P) WITH * RETURN length(e)",
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WITH * WITH * RETURN length(p)")) {
      LogicalOperator root = plan(query).root();
      assertTrue(find(root, LogicalOperator.PathPropertyProbe.class).isEmpty(), query);
      for (LogicalOperator.RecursiveExtend extend :
          find(root, LogicalOperator.RecursiveExtend.class)) {
        assertFalse(extend.trackPath(), query);
      }
    }
  }

  @Test
  void aCarriedPathTracksWhenALaterClauseReadsItsValue() {
    for (String query :
        List.of(
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WITH * RETURN p",
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WITH * RETURN nodes(p)",
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WITH * WITH * RETURN rels(p)",
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WITH * WHERE is_trail(p) RETURN b.id",
            "MATCH (a:P)-[e:KNOWS*1..2]->(b:P) WITH * RETURN e")) {
      boolean tracked = false;
      for (LogicalOperator.RecursiveExtend extend :
          find(plan(query).root(), LogicalOperator.RecursiveExtend.class)) {
        tracked |= extend.trackPath();
      }
      assertTrue(tracked, query);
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

  /**
   * A path read only in parts keeps only the properties those parts name: the node build side and
   * the relationship build side scan just them, and the end nodes carry just them into the value.
   */
  @Test
  void partReadsKeepOnlyTheReadProperties() {
    LogicalPlan plan =
        plan(
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WITH p, properties(rels(p), 'w') AS ws"
                + " RETURN ws, length(p), properties(nodes(p), 'name')");
    LogicalOperator.PathPropertyProbe probe =
        find(plan.root(), LogicalOperator.PathPropertyProbe.class).getFirst();
    LogicalOperator.ScanNodeTable nodes =
        assertInstanceOf(LogicalOperator.ScanNodeTable.class, probe.nodeBuild().orElseThrow());
    assertEquals(List.of("name"), propertyNames(nodes.properties()));
    LogicalOperator.Extend rels =
        find(probe.relBuild().orElseThrow(), LogicalOperator.Extend.class).getFirst();
    assertEquals(List.of("w", "_ID"), propertyNames(rels.properties()));
    for (LogicalOperator.ScanNodeTable scan :
        find(plan.root(), LogicalOperator.ScanNodeTable.class)) {
      assertFalse(propertyNames(scan.properties()).contains("id"), plan.explain());
    }

    LogicalOperator.PathPropertyProbe lengthAndIds =
        find(
                plan("MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN id(nodes(p)[2]), length(p)")
                    .root(),
                LogicalOperator.PathPropertyProbe.class)
            .getFirst();
    assertTrue(lengthAndIds.nodeBuild().isEmpty());
    assertTrue(lengthAndIds.relBuild().isEmpty());
  }

  /** A whole read keeps every property, also when other uses read parts. */
  @Test
  void aWholeReadKeepsEveryProperty() {
    LogicalOperator.PathPropertyProbe probe =
        find(
                plan("MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN length(p), nodes(p)").root(),
                LogicalOperator.PathPropertyProbe.class)
            .getFirst();
    LogicalOperator.ScanNodeTable nodes =
        assertInstanceOf(LogicalOperator.ScanNodeTable.class, probe.nodeBuild().orElseThrow());
    assertEquals(List.of("id", "name"), propertyNames(nodes.properties()));
  }

  /** A null test of a path or recursive relationship reads its length, so nothing is tracked. */
  @Test
  void nullTestsTrackNothing() {
    for (String query :
        List.of(
            "OPTIONAL MATCH p = (a:P {id: 1})-[:KNOWS* SHORTEST 1..3]->(b:P {id: 2})"
                + " RETURN CASE WHEN p IS NULL THEN -1 ELSE length(p) END",
            "MATCH (a:P) OPTIONAL MATCH (a)-[e:KNOWS*1..2]->(b:P) RETURN e IS NOT NULL")) {
      LogicalOperator root = plan(query).root();
      assertTrue(find(root, LogicalOperator.PathPropertyProbe.class).isEmpty(), query);
      for (LogicalOperator.RecursiveExtend extend :
          find(root, LogicalOperator.RecursiveExtend.class)) {
        assertFalse(extend.trackPath(), query);
      }
    }
  }

  /**
   * The relationship build side keeps only relationships that pass the recursive predicate when the
   * predicate cannot fail; any other predicate leaves the build side unfiltered.
   */
  @Test
  void theRelationshipBuildSideIsFilteredBySafePredicates() {
    LogicalOperator.PathPropertyProbe filtered =
        find(
                plan("MATCH p = (a:P)-[:KNOWS*1..2 (r, _ | WHERE r.w > 1 AND r.since IS NOT"
                        + " NULL)]->(b:P) RETURN properties(rels(p), 'w')")
                    .root(),
                LogicalOperator.PathPropertyProbe.class)
            .getFirst();
    assertEquals(1, find(filtered.relBuild().orElseThrow(), LogicalOperator.Filter.class).size());
    LogicalOperator.PathPropertyProbe unfiltered =
        find(
                plan("MATCH p = (a:P)-[:KNOWS*1..2 (r, _ | WHERE 10 / r.w > 1)]->(b:P)"
                        + " RETURN properties(rels(p), 'w')")
                    .root(),
                LogicalOperator.PathPropertyProbe.class)
            .getFirst();
    assertTrue(find(unfiltered.relBuild().orElseThrow(), LogicalOperator.Filter.class).isEmpty());
  }

  private static List<String> propertyNames(List<BoundExpression.PropertyExpression> properties) {
    List<String> out = new ArrayList<>();
    for (BoundExpression.PropertyExpression property : properties) {
      out.add(property.propertyName());
    }
    return out;
  }
}
