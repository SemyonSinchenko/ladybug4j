package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlanEstimates;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Copy-on-write rewrites, operator IDs, estimates, and planner-output shape. */
class OptimizablePlanTest {

  @Test
  void replacingTheTopJoinsBuildScanSharesEveryOtherSubtree() {
    LogicalPlan plan = PlannerFixtures.benchmark(3);
    String explain = plan.explain();
    // #1 is the top hash join; its build side is #8 FILTER over #9 SCAN_NODE_TABLE of post.
    ScanNodeTable scan = (ScanNodeTable) plan.operator(9);
    ScanNodeTable copy =
        new ScanNodeTable(
            scan.node(),
            scan.tableIds(),
            scan.properties(),
            scan.scanType(),
            scan.primaryKeyScan(),
            scan.pushedPredicates(),
            scan.alternatives(),
            null);
    LogicalPlan rewritten = PlanRewrites.replace(plan, 9, copy);
    assertSame(copy, rewritten.operator(9));
    for (int id = 2; id <= 7; id++) {
      assertSame(plan.operator(id), rewritten.operator(id), "probe subtree #" + id);
    }
    for (int id : List.of(0, 1, 8)) {
      assertNotSame(plan.operator(id), rewritten.operator(id), "path operator #" + id);
    }
    assertEquals(plan, rewritten);
    assertEquals(explain, plan.explain(), "the original plan is untouched");
    assertEquals(PlannerFixtures.benchmark(3), plan);
  }

  @TestFactory
  Stream<DynamicTest> operatorIdsRoundTripAndMatchExplain() {
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      LogicalPlan plan = PlannerFixtures.benchmark(query);
                      Map<LogicalOperator, Integer> occurrences = new IdentityHashMap<>();
                      for (LogicalOperator operator : plan.operators()) {
                        occurrences.merge(operator, 1, Integer::sum);
                      }
                      String explain = plan.explain();
                      for (int id = 0; id < plan.operators().size(); id++) {
                        LogicalOperator operator = plan.operator(id);
                        assertTrue(
                            explain.contains("#" + id + " " + operator.type().printName() + "["),
                            "#" + id);
                        if (occurrences.get(operator) == 1) {
                          assertEquals(id, plan.operatorId(operator));
                          assertSame(operator, plan.operator(plan.operatorId(operator)));
                        } else {
                          assertThrows(
                              PlannerInvariantException.class, () -> plan.operatorId(operator));
                        }
                      }
                    }));
  }

  @Test
  void estimatesPrintUnderExactlyTheAnnotatedOperators() throws IOException {
    LogicalPlan plan = PlannerFixtures.benchmark(9);
    LogicalPlan estimated =
        plan.withEstimates(PlanEstimates.builder(plan).set(1, 12, 40).set(11, 9, 9).build());
    String golden = Files.readString(BenchmarkPlanGoldenTest.GOLDENS.resolve("q09.logical"));
    String explain = estimated.explain();
    List<String> estimateLines = new ArrayList<>();
    StringBuilder withoutEstimates = new StringBuilder();
    for (String line : explain.split("\n", -1)) {
      if (line.trim().startsWith("estimate:")) {
        estimateLines.add(line);
      } else {
        withoutEstimates.append(line).append('\n');
      }
    }
    assertEquals(
        List.of("  estimate: cardinality=12 cost=40", "      estimate: cardinality=9 cost=9"),
        estimateLines);
    assertTrue(explain.contains("#1 HASH_JOIN[l._ID]\n  schema: "), explain);
    assertTrue(
        explain.contains(
            "#11 SCAN_NODE_TABLE[l._ID l.name]\n      schema: g0{_10_l._ID,_10_l.name}\n"
                + "      estimate: cardinality=9 cost=9\n"),
        explain);
    assertEquals(golden.substring(golden.indexOf('\n') + 1) + "\n", withoutEstimates.toString());
    assertEquals(plan, estimated);
    assertEquals(plan.hashCode(), estimated.hashCode());
  }

  @Test
  void removingTheFlattenBelowADistinctIsCaughtAtFactorized() {
    BoundStatement statement = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(5));
    LogicalPlan plan = PlannerFixtures.benchmark(5);
    int distinctId = -1;
    for (int id = 0; id < plan.operators().size(); id++) {
      if (plan.operator(id) instanceof Distinct distinct && distinct.child() instanceof Flatten) {
        distinctId = id;
      }
    }
    assertTrue(distinctId >= 0, "query 5 flattens below its distinct");
    LogicalOperator distinct = plan.operator(distinctId);
    LogicalOperator unflattened =
        PlanRewrites.replaceChild(distinct, 0, ((Flatten) distinct.children().getFirst()).child());
    LogicalPlan broken = PlanRewrites.replace(plan, distinctId, unflattened);
    PlannerInvariantException e =
        assertThrows(
            PlannerInvariantException.class,
            () -> PlanValidator.validate(broken, statement, Checkpoint.FACTORIZED));
    assertTrue(
        e.getMessage().startsWith("FACTORIZED checkpoint, operator #" + distinctId + " DISTINCT"),
        e.getMessage());
  }

  @TestFactory
  Stream<DynamicTest> plannerOutputCarriesNoRewriteOnlyShape() {
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      LogicalPlan plan = PlannerFixtures.benchmark(query);
                      assertTrue(plan.estimates().isEmpty());
                      for (LogicalOperator operator : plan.operators()) {
                        switch (operator) {
                          case HashJoin join -> assertEquals(SipInfo.NONE, join.sipInfo());
                          case Intersect intersect ->
                              assertEquals(SipInfo.NONE, intersect.sipInfo());
                          case ScanNodeTable scan -> {
                            assertEquals(ScanNodeTableType.SCAN, scan.scanType());
                            assertTrue(scan.pushedPredicates().isEmpty());
                          }
                          case Extend extend -> assertTrue(extend.pushedPredicates().isEmpty());
                          case RecursiveExtend extend -> {
                            assertTrue(extend.limit().isEmpty());
                            assertTrue(!extend.inputNodeMasked() && !extend.outputNodeMasked());
                          }
                          case OrderBy orderBy -> {
                            assertTrue(orderBy.skip().isEmpty());
                            assertTrue(orderBy.limit().isEmpty());
                          }
                          default ->
                              assertTrue(
                                  operator.type() != LogicalOperatorType.SEMI_MASKER
                                      && operator.type() != LogicalOperatorType.ACCUMULATE);
                        }
                      }
                    }));
  }
}
