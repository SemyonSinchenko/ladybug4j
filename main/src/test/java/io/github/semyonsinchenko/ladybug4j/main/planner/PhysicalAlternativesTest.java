package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.main.planner.PlannerFixtures.benchmark;
import static io.github.semyonsinchenko.ladybug4j.main.planner.ReferencePlanTest.all;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.ExistenceCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.IntersectCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.PrimaryKeyLookupCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Physical alternatives are recorded, never chosen. */
class PhysicalAlternativesTest {

  private static List<String> primaryKeyCandidates(LogicalPlan plan) {
    List<String> result = new ArrayList<>();
    for (ScanNodeTable scan : all(plan, ScanNodeTable.class)) {
      assertEquals(ScanNodeTableType.SCAN, scan.scanType());
      for (PhysicalAlternative alternative : scan.alternatives()) {
        if (alternative instanceof PrimaryKeyLookupCandidate candidate) {
          result.add(candidate.key().render() + "=" + candidate.value().render());
        }
      }
    }
    return result;
  }

  @Test
  void primaryKeyEqualitiesAreLookupCandidates() {
    Map<Integer, String> expected =
        Map.of(
            3, "post.ID=962077547172",
            7, "p.ID=1786706544494",
            21, "p.ID=1649268446863",
            26, "p.ID=10995116287854");
    for (int q = 1; q <= 30; q++) {
      List<String> candidates = primaryKeyCandidates(benchmark(q));
      if (expected.containsKey(q)) {
        assertEquals(List.of(expected.get(q)), candidates, "q" + q);
      } else {
        assertEquals(List.of(), candidates, "q" + q);
      }
    }
  }

  private static ParameterValues id(BoundValue value) {
    return ParameterValues.of(Map.of("id", value));
  }

  @Test
  void parameterLookupCandidate() {
    String query = "MATCH (p:Post) WHERE p.ID = $id RETURN p.ID";
    LogicalPlan one = PlannerFixtures.plan(query, id(BoundValue.IntegerValue.int64(1)));
    assertEquals(List.of("p.ID=$id"), primaryKeyCandidates(one));
    LogicalPlan other =
        PlannerFixtures.plan(query, id(BoundValue.IntegerValue.int64(962077547172L)));
    assertEquals(one, other);
    assertEquals(one.explain(), other.explain());
  }

  @Test
  void untypedNullParameterLookup() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (p:Post) WHERE p.ID = $id RETURN p.ID", id(new BoundValue.NullValue()));
    assertEquals(List.of("p.ID=$id"), primaryKeyCandidates(plan));
    ScanNodeTable scan = all(plan, ScanNodeTable.class).getFirst();
    PrimaryKeyLookupCandidate candidate =
        (PrimaryKeyLookupCandidate) scan.alternatives().getFirst();
    assertEquals(LogicalType.INT64, candidate.value().type());
  }

  @Test
  void nonKeyEqualityIsNotALookupCandidate() {
    assertEquals(List.of(), primaryKeyCandidates(benchmark(6)));
  }

  @Test
  void positiveCountComparisonsAreExistenceCandidates() {
    for (int q = 21; q <= 30; q++) {
      Aggregate aggregate = all(benchmark(q), Aggregate.class).getFirst();
      assertTrue(
          aggregate.alternatives().stream().anyMatch(ExistenceCandidate.class::isInstance),
          "q" + q);
      assertEquals(1, aggregate.aggregates().size(), "the full aggregate is still computed");
    }
  }

  @Test
  void keyedAggregatesHaveNoCountCandidate() {
    for (int q : List.of(11, 17, 19)) {
      assertEquals(
          List.of(), all(benchmark(q), Aggregate.class).getFirst().alternatives(), "q" + q);
    }
    for (int q : List.of(12, 13, 14, 15, 16, 18)) {
      assertEquals(
          List.of(), all(benchmark(q), Aggregate.class).getFirst().alternatives(), "q" + q);
    }
  }

  @Test
  void cycleJoinOffersAnIntersection() {
    HashJoin closing = all(benchmark(30), HashJoin.class).getFirst();
    assertEquals(
        List.of("creator._ID"),
        closing.alternatives().stream()
            .filter(IntersectCandidate.class::isInstance)
            .map(a -> ((IntersectCandidate) a).intersectNodeId().render())
            .toList());
  }

  @Test
  void boundAndUnboundNodesCarryNoChosenAccess() {
    for (int q = 1; q <= 30; q++) {
      for (LogicalOperator operator : benchmark(q).operators()) {
        for (PhysicalAlternative alternative : operator.alternatives()) {
          assertTrue(alternative.render().length() > 0);
        }
      }
    }
  }
}
