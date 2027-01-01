package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A node left without its label plans as the labelled node when label pruning narrows it to the
 * same table (binder query-binding spec "Post-binding rewrites" and "Node and relationship pattern
 * binding"): its domain, degrees and property reads follow the pruned tables, and the endpoint of a
 * variable-length relationship of at least one step is pruned too.
 */
class LabelPrunedNodePlanningTest {

  /** Sizes of the LDBC SNB SF0.1 tables the queries read. */
  private static final PlannerStatistics STATISTICS =
      new StatisticsBuilder()
          .node("Place", 1460, "name", 1460)
          .node("Person", 1528, "firstName", 400)
          .node("Post", 135701)
          .node("Comment", 151043)
          .node("Forum", 13750)
          .node("Tag", 16080)
          .node("Tagclass", 71)
          .node("Organisation", 7955)
          .rel("personIsLocatedIn", 1528, 1528, 1, 1400, 20)
          .rel("postHasCreator", 135701, 135701, 1, 1500, 2000)
          .rel("commentHasCreator", 151043, 151043, 1, 1500, 2000)
          .rel("knows", 14073, 1300, 300, 1300, 300)
          .build();

  private static String plan(String query) {
    return Optimizer.optimize(
            PlannerFixtures.bind(query),
            Optional.of(STATISTICS),
            TestStatistics.SNAPSHOT,
            OptimizerRules.none().sequence())
        .plan()
        .explain();
  }

  @Test
  void anUnlabelledNodeNarrowedByItsRelationshipPlansAsTheLabelledOne() {
    assertEquals(
        plan(
            "MATCH (l:Place)<-[:personIsLocatedIn]-(p:Person)<-[:postHasCreator]-(post:Post)"
                + " WHERE l.name = 'Mumbai' AND post.content CONTAINS 'Copernicus'"
                + " RETURN count(*)"),
        plan(
            "MATCH (l:Place)<-[:personIsLocatedIn]-(p:Person)<-[:postHasCreator]-(post)"
                + " WHERE l.name = 'Mumbai' AND post.content CONTAINS 'Copernicus'"
                + " RETURN count(*)"));
  }

  /**
   * The count of a pruned node's primary key reads its internal ID, as the labelled node's does;
   * the aggregate keeps the key's structural name, which later references already use.
   */
  @Test
  void aCountOfAPrunedNodesPrimaryKeyPlansAsTheLabelledOne() {
    String labelled =
        plan(
            "MATCH (p:Person)-[:knows]->(f:Person) WHERE p.firstName = 'John'"
                + " RETURN count(f.ID), count(DISTINCT f.ID)");
    assertEquals(
        labelled
            .replace("COUNT(_2_f._ID)", "COUNT(_2_f.ID)")
            .replace("COUNT(DISTINCT _2_f._ID)", "COUNT(DISTINCT _2_f.ID)"),
        plan(
            "MATCH (p:Person)-[:knows]->(f) WHERE p.firstName = 'John'"
                + " RETURN count(f.ID), count(DISTINCT f.ID)"));
  }

  @Test
  void anUnlabelledEndpointOfAWalkPlansAsTheLabelledOne() {
    assertEquals(
        plan(
            "MATCH (p:Person {ID: 933})-[:knows*1..3]-(f:Person) WHERE f.firstName = 'John'"
                + " RETURN f.lastName"),
        plan(
            "MATCH (p:Person {ID: 933})-[:knows*1..3]-(f) WHERE f.firstName = 'John'"
                + " RETURN f.lastName"));
  }
}
