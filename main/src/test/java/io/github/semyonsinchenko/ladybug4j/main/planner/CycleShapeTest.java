package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.optimizer.CycleShape;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Cycle shapes of query graphs (optimizer rules spec "Closure-sample join-order estimates"): one
 * key for every rotation and direction of a cycle, each simple cycle found once, and no shape for
 * cycles the sampler cannot read.
 */
class CycleShapeTest {

  /** The shapes of the cycles of {@code statement}'s match graphs, in discovery order. */
  static List<CycleShape> shapes(BoundStatement statement) {
    List<CycleShape> shapes = new ArrayList<>();
    for (QueryGraph graph : graphs(statement)) {
      for (CycleShape.Cycle cycle : CycleShape.cyclesOf(graph)) {
        CycleShape.of(cycle).ifPresent(shapes::add);
      }
    }
    return shapes;
  }

  static List<CycleShape.Cycle> cycles(String query) {
    List<CycleShape.Cycle> cycles = new ArrayList<>();
    for (QueryGraph graph : graphs(PlannerFixtures.bind(query))) {
      cycles.addAll(CycleShape.cyclesOf(graph));
    }
    return cycles;
  }

  private static List<QueryGraph> graphs(BoundStatement statement) {
    List<QueryGraph> graphs = new ArrayList<>();
    BoundRegularQuery query = (BoundRegularQuery) statement;
    for (NormalizedQueryPart part : query.singleQueries().getFirst().queryParts()) {
      for (BoundReadingClause reading : part.readingClauses()) {
        if (reading instanceof BoundMatchClause clause) {
          graphs.addAll(clause.collection().graphs());
        }
      }
    }
    return graphs;
  }

  private static String key(String query) {
    List<CycleShape> shapes = shapes(PlannerFixtures.bind(query));
    assertEquals(1, shapes.size(), query);
    return shapes.getFirst().key();
  }

  @Test
  void everyRotationAndDirectionOfACycleHasOneKey() {
    String key =
        key(
            "MATCH (c:Comment)-[:commentHasCreator]->(p:Person),"
                + " (c)-[:replyOfPost]->(m:Post)-[:postHasCreator]->(p) RETURN c.ID");
    assertEquals(
        key,
        key(
            "MATCH (p:Person)<-[:postHasCreator]-(m:Post)<-[:replyOfPost]-(c:Comment)"
                + "-[:commentHasCreator]->(p) RETURN c.ID"));
    assertEquals(
        key,
        key(
            "MATCH (m:Post)-[:postHasCreator]->(p:Person)<-[:commentHasCreator]-(c:Comment),"
                + " (c)-[:replyOfPost]->(m) RETURN c.ID"));
    // Another relationship direction is another shape.
    assertNotEquals(
        key("MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(a) RETURN a.ID"),
        key(
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)<-[:knows]-(a) RETURN"
                + " a.ID"));
    assertEquals(
        key("MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(a) RETURN a.ID"),
        key(
            "MATCH (x:Person)<-[:knows]-(y:Person)<-[:knows]-(z:Person)<-[:knows]-(x) RETURN"
                + " x.ID"));
  }

  @Test
  void eachSimpleCycleIsFoundOnce() {
    // A square with one diagonal: two triangles and the square.
    assertEquals(
        3,
        cycles(
                "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(d:Person),"
                    + " (d)-[:knows]->(a), (a)-[:knows]->(c) RETURN a.ID")
            .size());
    // Two relationships between the same nodes close a cycle of two.
    assertEquals(
        1, cycles("MATCH (a:Person)-[:knows]->(b:Person), (b)-[:knows]->(a) RETURN a.ID").size());
    assertEquals(
        0, cycles("MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) RETURN a.ID").size());
  }

  @Test
  void longUndirectedRecursiveOrMultiTableCyclesHaveNoShape() {
    // Seven relationships: longer than the sampled limit.
    assertEquals(
        0,
        cycles(
                "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(d:Person)"
                    + "-[:knows]->(e:Person)-[:knows]->(f:Person)-[:knows]->(g:Person)-[:knows]->(a)"
                    + " RETURN a.ID")
            .size());
    assertEquals(
        1,
        cycles(
                "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(d:Person)"
                    + "-[:knows]->(e:Person)-[:knows]->(f:Person)-[:knows]->(a) RETURN a.ID")
            .size());
    assertTrue(
        shapes(
                PlannerFixtures.bind(
                    "MATCH (a:Person)-[:knows]-(b:Person)-[:knows]->(c:Person)-[:knows]->(a)"
                        + " RETURN a.ID"))
            .isEmpty(),
        "undirected");
    assertTrue(
        shapes(
                PlannerFixtures.bind(
                    "MATCH (a:Person)-[:knows*1..2]->(b:Person)-[:knows]->(a) RETURN a.ID"))
            .isEmpty(),
        "recursive");
    assertTrue(
        shapes(
                PlannerFixtures.bind(
                    "MATCH (p:Person)-[:likeComment|likePost]->(m)"
                        + "-[:commentHasCreator|postHasCreator]->(q:Person)-[:knows]->(p)"
                        + " RETURN p.ID"))
            .isEmpty(),
        "a node of two tables");
    // Label pruning leaves an unlabelled node between two knows relationships one table.
    assertEquals(
        1,
        shapes(
                PlannerFixtures.bind(
                    "MATCH (a)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(a) RETURN"
                        + " b.ID"))
            .size(),
        "a node pruned to one table");
  }
}
