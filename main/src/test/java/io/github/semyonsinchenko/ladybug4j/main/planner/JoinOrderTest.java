package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.LookupJoinEstimates;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.SipInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import org.junit.jupiter.api.Test;

/**
 * Cost-based join order (task 5.1) and the planner SIP prohibitions (task 5.2): statistics choose
 * the start node, equal costs keep the first enumerated plan, every choice keeps reference results,
 * and prohibitions follow the planner estimates.
 */
class JoinOrderTest {

  /** The node of the scan at the bottom of the probe-side chain: where execution starts. */
  private static String startNode(LogicalOperator root) {
    LogicalOperator current = root;
    while (!current.children().isEmpty()) {
      current = current.children().getFirst();
    }
    return ((ScanNodeTable) current).node().internalId().rawVariableName();
  }

  @Test
  void statisticsChooseTheStartNodeOfQueryTwo() {
    BoundStatement statement = PlanEquivalenceTest.bound(2);
    PlannerStatistics fewPersons =
        new StatisticsBuilder()
            .node("Person", 10, "firstName", 5, "lastName", 5)
            .node("Post", 100_000)
            .rel("postHasCreator", 100_000, 100_000, 1, 10, 50_000)
            .build();
    PlannerStatistics fewPosts =
        new StatisticsBuilder()
            .node("Person", 100_000, "firstName", 5, "lastName", 5)
            .node("Post", 10)
            .rel("postHasCreator", 10, 10, 1, 10, 1)
            .build();
    LogicalPlan personFirst =
        Optimizer.optimize(statement, Optional.of(fewPersons), TestStatistics.SNAPSHOT).plan();
    LogicalPlan postFirst =
        Optimizer.optimize(statement, Optional.of(fewPosts), TestStatistics.SNAPSHOT).plan();
    assertEquals("p", startNode(personFirst.root()), personFirst.explain());
    assertEquals("post", startNode(postFirst.root()), postFirst.explain());
    LogicalPlan reference = Planner.plan(statement);
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph = BenchmarkOptimizationTest.graph(statement, 2, seed);
      List<String> expected =
          PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(reference, graph));
      assertEquals(
          expected, PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(personFirst, graph)));
      assertEquals(
          expected, PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(postFirst, graph)));
    }
  }

  @Test
  void equalCostsKeepTheFirstEnumeratedPlan() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.firstName, b.firstName");
    PlannerStatistics symmetric =
        new StatisticsBuilder().node("Person", 1000).rel("knows", 4000, 800, 9, 800, 9).build();
    CardinalityEstimator estimator =
        CardinalityEstimator.of(statement, symmetric, CardinalityEstimator.Mode.PLANNING);
    NativeCostModel model = new NativeCostModel(estimator);
    EnumeratedPlans plans =
        JoinOrderEnumerator.enumerate(statement, new CostBasedRetention(model)).getFirst();
    long best = Long.MAX_VALUE;
    int first = -1;
    int ties = 0;
    for (int i = 0; i < plans.plans().size(); i++) {
      long cost = model.cost(plans.plans().get(i));
      if (cost < best) {
        best = cost;
        first = i;
        ties = 1;
      } else if (cost == best) {
        ties++;
      }
    }
    assertTrue(ties >= 2, "the symmetric statistics tie two plans: " + ties);
    List<String> tiedEncodings = new ArrayList<>();
    for (LogicalOperator plan : plans.plans()) {
      if (model.cost(plan) == best) {
        tiedEncodings.add(new LogicalPlan(plan, statement.statementResult()).encodeJoin());
      }
    }
    String firstEncoding = tiedEncodings.getFirst();
    assertTrue(
        tiedEncodings.stream().anyMatch(encoding -> !encoding.equals(firstEncoding)),
        "the tied plans differ in join order: " + tiedEncodings);
    String expected =
        "graph 0: plan "
            + (first + 1)
            + " of "
            + plans.plans().size()
            + ", cost "
            + best
            + ", "
            + firstEncoding;
    PassSequence joinOrderOnly =
        PassSequence.of(List.of(PassSequence.nativeOrder().passes().get(0)));
    for (int run = 0; run < 5; run++) {
      OptimizedPlan optimized =
          Optimizer.optimize(statement, Optional.of(symmetric), TestStatistics.SNAPSHOT);
      assertEquals(expected, optimized.trace().entries().getFirst().reasons().getFirst());
      LogicalPlan assembled =
          Optimizer.optimize(
                  statement, Optional.of(symmetric), TestStatistics.SNAPSHOT, joinOrderOnly)
              .plan();
      assertEquals(firstEncoding, assembled.encodeJoin(), "run " + run);
    }
  }

  /** The encodings of the cost-based complete plans of {@code query}'s only query graph. */
  private static List<String> costBasedEncodings(String query) {
    BoundStatement statement = PlannerFixtures.bind(query);
    PlannerStatistics statistics =
        TestStatistics.of(BenchmarkOptimizationTest.graph(statement, 0, 1));
    NativeCostModel model =
        new NativeCostModel(
            CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING));
    List<String> encodings = new ArrayList<>();
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CostBasedRetention(model), model)
            .getFirst()
            .plans()) {
      encodings.add(new LogicalPlan(plan, statement.statementResult()).encodeJoin());
    }
    return encodings;
  }

  @Test
  void unfilteredExtensionChainsAreNotContinued() {
    List<String> encodings =
        costBasedEncodings(
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)"
                + " RETURN a.firstName, b.firstName, c.firstName");
    assertTrue(!encodings.isEmpty());
    for (String encoding : encodings) {
      assertTrue(!encoding.contains("E(c)E(b)S(a)"), encoding);
      assertTrue(!encoding.contains("E(a)E(b)S(c)"), encoding);
    }
  }

  @Test
  void hashJoinCandidatesAreGatedByTheSubgraphMaximumCost() {
    String query = "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) RETURN count(*)";
    BoundStatement statement = PlannerFixtures.bind(query);
    PlannerStatistics statistics =
        TestStatistics.of(BenchmarkOptimizationTest.graph(statement, 0, 1));
    NativeCostModel model =
        new NativeCostModel(
            CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING));
    List<EnumeratedPlans> ungated =
        JoinOrderEnumerator.enumerate(statement, new CostBasedRetention(model), model);
    assertTrue(operatorCount(ungated, HashJoin.class) > 0);
    // A candidate costing the maximum is never below a subgraph's maximum cost, as in native.
    LookupJoinEstimates neverBelow =
        new LookupJoinEstimates() {
          @Override
          public long cardinality(LogicalOperator plan) {
            return model.cardinality(plan);
          }

          @Override
          public long cost(LogicalOperator plan) {
            return model.cost(plan);
          }

          @Override
          public long hashJoinCandidateCost(
              LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
            return Long.MAX_VALUE;
          }

          @Override
          public OptionalDouble extendFanoutUncertainty(LogicalOperator.Extend extend) {
            return model.extendFanoutUncertainty(extend);
          }
        };
    List<EnumeratedPlans> gated =
        JoinOrderEnumerator.enumerate(statement, new CostBasedRetention(model), neverBelow);
    assertEquals(0, operatorCount(gated, HashJoin.class));
    assertTrue(!gated.getFirst().plans().isEmpty(), "the star from b completes without a join");
  }

  @Test
  void costBasedEnumerationOffersNoIntersectionUntilTheProcessorRunsOne() {
    BoundStatement statement = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(30));
    PlannerStatistics statistics =
        TestStatistics.of(BenchmarkOptimizationTest.graph(statement, 0, 1));
    NativeCostModel model =
        new NativeCostModel(
            CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING));
    List<EnumeratedPlans> costed =
        JoinOrderEnumerator.enumerate(statement, new CostBasedRetention(model), model);
    assertEquals(0, operatorCount(costed, Intersect.class));
    assertTrue(operatorCount(costed, HashJoin.class) > 0, "cycles close through hash joins");
    List<EnumeratedPlans> canonical =
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention());
    assertTrue(operatorCount(canonical, Intersect.class) > 0);
  }

  private static int operatorCount(List<EnumeratedPlans> enumerated, Class<?> type) {
    int count = 0;
    for (EnumeratedPlans plans : enumerated) {
      for (EnumeratedPlans.RetainedSubgraph subgraph : plans.retained()) {
        for (LogicalOperator plan : subgraph.plans()) {
          count += operatorCount(plan, type);
        }
      }
    }
    return count;
  }

  private static int operatorCount(LogicalOperator operator, Class<?> type) {
    int count = type.isInstance(operator) ? 1 : 0;
    for (LogicalOperator child : operator.children()) {
      count += operatorCount(child, type);
    }
    return count;
  }

  @Test
  void truncatedEnumerationIsReported() {
    // A five-arm star exceeds the cost-based retention of its middle levels.
    StringBuilder match = new StringBuilder("MATCH ");
    StringBuilder result = new StringBuilder(" RETURN c.firstName");
    for (int arm = 0; arm < 5; arm++) {
      match.append(arm == 0 ? "" : ", ").append("(c:Person)-[:knows]->(a" + arm + ":Person)");
      result.append(", a" + arm + ".firstName");
    }
    BoundStatement statement = PlannerFixtures.bind(match.toString() + result);
    PlannerStatistics statistics =
        TestStatistics.of(BenchmarkOptimizationTest.graph(statement, 0, 1));
    CardinalityEstimator estimator =
        CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING);
    NativeCostModel model = new NativeCostModel(estimator);
    EnumeratedPlans plans =
        JoinOrderEnumerator.enumerate(statement, new CostBasedRetention(model), model).getFirst();
    assertTrue(plans.truncated(), plans.truncatedPerLevel().toString());
    OptimizedPlan optimized =
        Optimizer.optimize(statement, Optional.of(statistics), TestStatistics.SNAPSHOT);
    List<String> reasons = optimized.trace().entries().getFirst().reasons();
    assertEquals(
        "graph 0: enumeration truncated per level " + plans.truncatedPerLevel(), reasons.getLast());
    BoundStatement small = PlanEquivalenceTest.bound(2);
    for (String reason :
        Optimizer.optimize(
                small,
                Optional.of(TestStatistics.of(BenchmarkOptimizationTest.graph(small, 2, 1))),
                TestStatistics.SNAPSHOT)
            .trace()
            .entries()
            .getFirst()
            .reasons()) {
      assertTrue(!reason.contains("truncated"), reason);
    }
  }

  /** A join-order step assembling the enumerated plan whose join encoding is {@code encoding}. */
  static OptimizerPass forced(BoundStatement statement, String encoding) {
    LogicalOperator chosen = null;
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
      if (new LogicalPlan(plan, statement.statementResult()).encodeJoin().equals(encoding)) {
        chosen = plan;
        break;
      }
    }
    assertNotNull(chosen, "no enumerated plan " + encoding);
    LogicalOperator graphPlan = chosen;
    return new OptimizerPass() {
      @Override
      public String nativeName() {
        return "JoinOrder";
      }

      @Override
      public boolean isNative() {
        return false;
      }

      @Override
      public Status status() {
        return Status.IMPLEMENTED;
      }

      @Override
      public LogicalOperator apply(LogicalOperator root, PassContext context) {
        return Planner.assemble(context.statement(), List.of(graphPlan)).root();
      }
    };
  }

  private static PassSequence upToProhibitions(OptimizerPass joinOrder) {
    return PassSequence.of(List.of(joinOrder, PassSequence.nativeOrder().passes().get(1)));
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

  @Test
  void aLargeProbeProhibitsProbeToBuildSip() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) RETURN c.length, p.firstName");
    OptimizerPass commentFirst = forced(statement, "HJ(p._ID){E(p)S(c)}{S(p)}");
    PlannerStatistics manyComments =
        new StatisticsBuilder()
            .node("Comment", 10_000)
            .node("Person", 100)
            .rel("commentHasCreator", 10_000, 10_000, 1, 100, 500)
            .build();
    PlannerStatistics fewComments =
        new StatisticsBuilder()
            .node("Comment", 400)
            .node("Person", 100)
            .rel("commentHasCreator", 400, 400, 1, 100, 20)
            .build();
    for (PlannerStatistics statistics : List.of(manyComments, fewComments)) {
      LogicalPlan plan =
          Optimizer.optimize(
                  statement,
                  Optional.of(statistics),
                  TestStatistics.SNAPSHOT,
                  upToProhibitions(commentFirst))
              .plan();
      HashJoin join = first(plan.root(), HashJoin.class);
      CardinalityEstimator estimator =
          CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING);
      long probe = estimator.cardinality(join.probe());
      long build = estimator.cardinality(join.build());
      assertEquals(
          probe > 5 * build ? SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD : SemiMaskPosition.NONE,
          join.sipInfo().position(),
          probe + " vs " + build);
    }
    LogicalPlan allowed =
        Optimizer.optimize(
                statement,
                Optional.of(fewComments),
                TestStatistics.SNAPSHOT,
                upToProhibitions(commentFirst))
            .plan();
    assertEquals(SemiMaskPosition.NONE, first(allowed.root(), HashJoin.class).sipInfo().position());
    LogicalPlan prohibited =
        Optimizer.optimize(
                statement,
                Optional.of(manyComments),
                TestStatistics.SNAPSHOT,
                upToProhibitions(commentFirst))
            .plan();
    assertEquals(
        SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD,
        first(prohibited.root(), HashJoin.class).sipInfo().position());
    OptimizedPlan full =
        Optimizer.optimize(
            statement,
            Optional.of(manyComments),
            TestStatistics.SNAPSHOT,
            PassSequence.nativeOrder().replace("JoinOrder", commentFirst));
    assertNotEquals(
        SemiMaskPosition.ON_PROBE,
        first(full.plan().root(), HashJoin.class).sipInfo().position(),
        "a prohibited join never gets probe-to-build SIP");
  }

  @Test
  void aProhibitionSetsOnlyTheSipPosition() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) RETURN c.length, p.firstName");
    PlannerStatistics manyComments =
        new StatisticsBuilder()
            .node("Comment", 10_000)
            .node("Person", 100)
            .rel("commentHasCreator", 10_000, 10_000, 1, 100, 500)
            .build();
    PassContext context =
        PassContext.create(statement, Optional.of(manyComments), TestStatistics.SNAPSHOT);
    LogicalOperator planned = forced(statement, "HJ(p._ID){E(p)S(c)}{S(p)}").apply(null, context);
    SipInfo carried =
        new SipInfo(
            SemiMaskPosition.NONE,
            SipDependency.BUILD_DEPENDS_ON_PROBE,
            SipDirection.BUILD_TO_PROBE);
    LogicalOperator withSip =
        PlanRewrites.transformUp(
            planned,
            operator ->
                operator instanceof HashJoin join
                    ? new HashJoin(
                        join.joinNodeIds(),
                        join.joinType(),
                        carried,
                        join.probe(),
                        join.build(),
                        join.alternatives(),
                        null)
                    : operator);
    LogicalOperator prohibited = PassSequence.nativeOrder().passes().get(1).apply(withSip, context);
    assertEquals(
        new SipInfo(
            SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD,
            SipDependency.BUILD_DEPENDS_ON_PROBE,
            SipDirection.BUILD_TO_PROBE),
        first(prohibited, HashJoin.class).sipInfo());
  }

  @Test
  void aSkewedIntersectionIsProhibited() {
    BoundStatement statement = PlanEquivalenceTest.bound(30);
    LogicalOperator intersectPlan = null;
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
      if (first(plan, Intersect.class) != null) {
        intersectPlan = plan;
        break;
      }
    }
    String encoding = new LogicalPlan(intersectPlan, statement.statementResult()).encodeJoin();
    PlannerStatistics skewed =
        new StatisticsBuilder()
            .node("Comment", 1_000_000)
            .node("Person", 10)
            .node("Post", 10)
            .rel("commentHasCreator", 1_000_000, 1_000_000, 1, 10, 100_000)
            .rel("replyOfPost", 1_000_000, 1_000_000, 1, 10, 100_000)
            .rel("postHasCreator", 10, 10, 1, 10, 1)
            .build();
    LogicalPlan plan =
        Optimizer.optimize(
                statement,
                Optional.of(skewed),
                TestStatistics.SNAPSHOT,
                upToProhibitions(forced(statement, encoding)))
            .plan();
    Intersect intersect = first(plan.root(), Intersect.class);
    CardinalityEstimator estimator =
        CardinalityEstimator.of(statement, skewed, CardinalityEstimator.Mode.PLANNING);
    long probe = estimator.cardinality(intersect.probe());
    boolean any = false;
    for (LogicalOperator build : intersect.builds()) {
      any |= probe / Math.max(1, estimator.cardinality(build)) > 5;
    }
    assertTrue(any, "the skewed statistics make some build ratio exceed SIP_RATIO");
    // Native v0.22.1 appendIntersect marks an over-ratio intersection PROHIBIT_PROBE_TO_BUILD; the
    // SIP pass, which this pass sequence stops before, may then still add build-to-probe masks.
    assertEquals(
        SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD, intersect.sipInfo().position(), plan.explain());
  }
}
