package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.main.planner.LogicalPlanInterpreter.WorkCounters;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargets;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.PrimaryKeyLookupCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PushedPredicate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskKeyType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Benchmark plans rewritten into the optimizer-only shapes: they validate at the rewrite
 * checkpoints, never at planner output, and the interpreter returns the reference results.
 */
class RewriteShapesTest {

  private static final List<Checkpoint> REWRITE_CHECKPOINTS =
      List.of(Checkpoint.FACTORIZED, Checkpoint.PHYSICAL_MAPPING);

  private static LogicalPlan reconstructed(LogicalPlan flattenFree) {
    return new LogicalPlan(Factorization.reconstruct(flattenFree.root()), flattenFree.result());
  }

  private static LogicalPlan stripped(LogicalPlan plan) {
    return new LogicalPlan(Factorization.strip(plan.root()), plan.result());
  }

  /** Valid at every checkpoint that allows rewrite shapes, rejected as planner output. */
  private static void assertValidRewrite(BoundStatement statement, LogicalPlan plan) {
    assertDoesNotThrow(
        () -> PlanValidator.validate(stripped(plan), statement, Checkpoint.FLATTEN_FREE));
    for (Checkpoint checkpoint : REWRITE_CHECKPOINTS) {
      assertDoesNotThrow(() -> PlanValidator.validate(plan, statement, checkpoint));
    }
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validate(plan, statement, Checkpoint.PLANNER_OUTPUT));
  }

  private static void assertRejectedEverywhere(BoundStatement statement, LogicalPlan plan) {
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validate(stripped(plan), statement, Checkpoint.FLATTEN_FREE));
    for (Checkpoint checkpoint :
        List.of(Checkpoint.PLANNER_OUTPUT, Checkpoint.FACTORIZED, Checkpoint.PHYSICAL_MAPPING)) {
      assertThrows(
          PlannerInvariantException.class,
          () -> PlanValidator.validate(plan, statement, checkpoint),
          checkpoint.name());
    }
  }

  private static InMemoryGraph graph(BoundStatement statement, int query, long seed) {
    return InMemoryGraph.random(
        PlanEquivalenceTest.catalog(), seed * 7919 + query, PlanEquivalenceTest.planted(statement));
  }

  private static int scanOf(LogicalPlan plan, String rawName) {
    for (int id = 0; id < plan.operators().size(); id++) {
      if (plan.operator(id) instanceof ScanNodeTable scan
          && scan.node().internalId().rawVariableName().equals(rawName)) {
        return id;
      }
    }
    throw new AssertionError("no scan of " + rawName);
  }

  // 8.3 Semi masks.

  /**
   * Query 2 with its join flipped so that the probe scans {@code post}, and the build-side person
   * chain masks that scan by build-to-probe SIP when {@code masked}.
   */
  private static LogicalPlan flippedQueryTwo(boolean masked) {
    LogicalPlan flattenFree = stripped(PlannerFixtures.benchmark(2));
    int joinId = -1;
    for (int id = 0; id < flattenFree.operators().size(); id++) {
      if (flattenFree.operator(id) instanceof HashJoin) {
        joinId = id;
      }
    }
    HashJoin join = (HashJoin) flattenFree.operator(joinId);
    ScanNodeTable postScan = (ScanNodeTable) join.build().children().getFirst();
    LogicalOperator build =
        masked
            ? new SemiMasker(
                SemiMaskKeyType.NODE,
                SemiMaskTargetType.SCAN_NODE,
                join.joinNodeIds().getFirst(),
                postScan.tableIds(),
                join.probe())
            : join.probe();
    HashJoin flipped =
        new HashJoin(
            join.joinNodeIds(),
            JoinType.INNER,
            masked ? SipInfo.BUILD_TO_PROBE : SipInfo.NONE,
            join.build(),
            build,
            join.alternatives(),
            null);
    return reconstructed(PlanRewrites.replace(flattenFree, joinId, flipped));
  }

  @Test
  void semiMaskReducesProbeScanRowsWithoutChangingResults() {
    BoundStatement statement = PlanEquivalenceTest.bound(2);
    LogicalPlan masked = flippedQueryTwo(true);
    LogicalPlan unmasked = flippedQueryTwo(false);
    assertValidRewrite(statement, masked);
    assertDoesNotThrow(
        () -> PlanValidator.validate(unmasked, statement, Checkpoint.PHYSICAL_MAPPING));
    int maskerId = -1;
    for (int id = 0; id < masked.operators().size(); id++) {
      if (masked.operator(id) instanceof SemiMasker) {
        maskerId = id;
      }
    }
    List<Integer> targets = SemiMaskTargets.resolve(masked, maskerId);
    assertEquals(1, targets.size());
    int probeScan = targets.getFirst();
    assertEquals(unmasked.operator(probeScan), masked.operator(probeScan));
    boolean strictlyFewer = false;
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph = graph(statement, 2, seed);
      LogicalPlanInterpreter.Run maskedRun = LogicalPlanInterpreter.run(masked, graph);
      LogicalPlanInterpreter.Run unmaskedRun = LogicalPlanInterpreter.run(unmasked, graph);
      assertEquals(
          PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(unmasked, graph)),
          PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(masked, graph)),
          "seed " + seed);
      long maskedRows = maskedRun.counters().rowsPerOperator()[probeScan];
      long unmaskedRows = unmaskedRun.counters().rowsPerOperator()[probeScan];
      assertTrue(maskedRows <= unmaskedRows, "seed " + seed);
      strictlyFewer |= maskedRows < unmaskedRows;
    }
    assertTrue(strictlyFewer, "some seeded build side filters post IDs");
  }

  // 9.1 Top-k.

  @Test
  void topKOrderByMatchesOrderByPlusLimit() {
    BoundStatement statement = PlanEquivalenceTest.bound(11);
    LogicalPlan reference = Planner.plan(statement);
    // #0 LIMIT, #1 MULTIPLICITY_REDUCER, #2 PROJECTION, #3 ORDER_BY.
    OrderBy orderBy = (OrderBy) reference.operator(3);
    OrderBy topK =
        new OrderBy(
            orderBy.keys(),
            orderBy.ascending(),
            OptionalLong.empty(),
            OptionalLong.of(1),
            orderBy.child());
    LogicalPlan variant =
        new LogicalPlan(PlanRewrites.replace(reference, 3, topK).operator(2), reference.result());
    assertTrue(variant.explain().contains("ORDER_BY[num_e LIMIT 1]"), variant.explain());
    assertValidRewrite(statement, variant);
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph = graph(statement, 11, seed);
      assertEquals(
          LogicalPlanInterpreter.execute(reference, graph),
          LogicalPlanInterpreter.execute(variant, graph),
          "seed " + seed);
    }
  }

  // 10.1 Chosen primary-key scan.

  /** Query 3 with its {@code post} scan chosen as a primary-key scan. */
  private static LogicalPlan primaryKeyQueryThree(boolean keepFilter, boolean keepCandidate) {
    LogicalPlan flattenFree = stripped(PlannerFixtures.benchmark(3));
    int scanId = scanOf(flattenFree, "post");
    ScanNodeTable scan = (ScanNodeTable) flattenFree.operator(scanId);
    PrimaryKeyLookupCandidate candidate =
        (PrimaryKeyLookupCandidate) scan.alternatives().getFirst();
    List<PhysicalAlternative> alternatives = keepCandidate ? scan.alternatives() : List.of();
    ScanNodeTable chosen =
        new ScanNodeTable(
            scan.node(),
            scan.tableIds(),
            scan.properties(),
            ScanNodeTableType.PRIMARY_KEY_SCAN,
            Optional.of(
                new PrimaryKeyScan(candidate.key(), candidate.value(), IndexAccessMode.NATIVE)),
            List.of(),
            alternatives,
            null);
    int replaced = keepFilter ? scanId : scanId - 1;
    assertTrue(keepFilter || flattenFree.operator(replaced) instanceof Filter);
    return reconstructed(PlanRewrites.replace(flattenFree, replaced, chosen));
  }

  @Test
  void primaryKeyScanReplacesItsFilterAndReadsLess() {
    BoundStatement statement = PlanEquivalenceTest.bound(3);
    LogicalPlan reference = Planner.plan(statement);
    LogicalPlan variant = primaryKeyQueryThree(false, false);
    assertValidRewrite(statement, variant);
    assertTrue(
        variant
            .explain()
            .contains("  scan: PRIMARY_KEY_SCAN(_0_post.ID=962077547172) mode=NATIVE\n"),
        variant.explain());
    assertTrue(variant.encodeJoin().endsWith("{IndexScan(post)}"), variant.encodeJoin());
    int referenceScan = scanOf(reference, "post");
    int variantScan = scanOf(variant, "post");
    long postTable = ((ScanNodeTable) reference.operator(referenceScan)).tableIds().getFirst();
    boolean compared = false;
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph = graph(statement, 3, seed);
      assertEquals(
          PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(reference, graph)),
          PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(variant, graph)),
          "seed " + seed);
      WorkCounters base = LogicalPlanInterpreter.run(reference, graph).counters();
      WorkCounters chosen = LogicalPlanInterpreter.run(variant, graph).counters();
      if (graph.rows(postTable).size() >= 2) {
        compared = true;
        assertTrue(chosen.propertyValuesRead() < base.propertyValuesRead(), "seed " + seed);
        assertTrue(
            chosen.rowsPerOperator()[variantScan] < base.rowsPerOperator()[referenceScan],
            "seed " + seed);
      }
    }
    assertTrue(compared, "some seeded graph has several posts");
  }

  @Test
  void primaryKeyScanMustConsumeItsConjunctAndCandidate() {
    BoundStatement statement = PlanEquivalenceTest.bound(3);
    assertRejectedEverywhere(statement, primaryKeyQueryThree(true, false));
    assertRejectedEverywhere(statement, primaryKeyQueryThree(false, true));
  }

  @Test
  void primaryKeyScanConsumesAConjunctWrittenValueFirst() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (post:Post) WHERE 962077547172 = post.ID RETURN post.ID");
    LogicalPlan flattenFree = stripped(Planner.plan(statement));
    int scanId = scanOf(flattenFree, "post");
    Filter filter = (Filter) flattenFree.operator(scanId - 1);
    ScanNodeTable scan = (ScanNodeTable) flattenFree.operator(scanId);
    BoundExpression value = filter.predicate().children().get(0);
    PropertyExpression key = (PropertyExpression) filter.predicate().children().get(1);
    ScanNodeTable chosen =
        new ScanNodeTable(
            scan.node(),
            scan.tableIds(),
            scan.properties(),
            ScanNodeTableType.PRIMARY_KEY_SCAN,
            Optional.of(new PrimaryKeyScan(key, value, IndexAccessMode.REBUILT)),
            List.of(),
            List.of(),
            null);
    assertValidRewrite(
        statement, reconstructed(PlanRewrites.replace(flattenFree, scanId - 1, chosen)));
  }

  // 11.1 Pushed predicates.

  /** Query 9 with {@code l.name = "Tallinn"} pushed onto the scan of {@code l}. */
  private static LogicalPlan pushedQueryNine(boolean keepFilter) {
    LogicalPlan reference = PlannerFixtures.benchmark(9);
    // #10 FILTER[EQUALS(l.name,Tallinn)] over #11 SCAN_NODE_TABLE[l._ID l.name].
    Filter filter = (Filter) reference.operator(10);
    ScanNodeTable scan = (ScanNodeTable) reference.operator(11);
    ScanNodeTable pushed =
        new ScanNodeTable(
            scan.node(),
            scan.tableIds(),
            scan.properties(),
            scan.scanType(),
            scan.primaryKeyScan(),
            List.of(new PushedPredicate(scan.properties().getFirst(), filter.predicate())),
            scan.alternatives(),
            null);
    return PlanRewrites.replace(reference, keepFilter ? 11 : 10, pushed);
  }

  @Test
  void pushedPredicateIsAHintBesideItsFilter() {
    BoundStatement statement = PlanEquivalenceTest.bound(9);
    LogicalPlan reference = Planner.plan(statement);
    LogicalPlan variant = pushedQueryNine(true);
    assertValidRewrite(statement, variant);
    assertTrue(
        variant.explain().contains("  predicates: _10_l.name: EQUALS(l.name,Tallinn)\n"),
        variant.explain());
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph = graph(statement, 9, seed);
      assertEquals(
          LogicalPlanInterpreter.execute(reference, graph),
          LogicalPlanInterpreter.execute(variant, graph),
          "seed " + seed);
      assertEquals(
          LogicalPlanInterpreter.run(reference, graph).counters(),
          LogicalPlanInterpreter.run(variant, graph).counters(),
          "pushed predicates change no counter");
    }
    assertRejectedEverywhere(statement, pushedQueryNine(false));
  }
}
