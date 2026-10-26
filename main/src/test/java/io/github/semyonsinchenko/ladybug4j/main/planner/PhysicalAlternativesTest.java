package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.main.planner.PlannerFixtures.benchmark;
import static io.github.semyonsinchenko.ladybug4j.main.planner.ReferencePlanTest.all;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.ExistenceCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.IntersectCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.PrimaryKeyLookupCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Physical alternatives are recorded, never chosen (task 3.5). */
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
