package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.comparison;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.int64;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.rel;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import org.junit.jupiter.api.Test;

/**
 * Every native {@code tryPlanLookupJoin} condition at its boundary, decided over hand-built plans
 * with table-driven estimates: the factorized and the flat outer cardinality against {@code
 * LOOKUP_JOIN_MAX_OUTER_CARDINALITY}, the extension depth against {@code
 * LOOKUP_JOIN_MAX_OUTER_EXTEND_DEPTH}, the trusted operators, missing degree statistics, the
 * fan-out uncertainty against the inner cardinality, properties to fetch, a bare inner scan, and
 * the maximum cost.
 */
class LookupJoinCandidateTest {

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);
  private final NodeExpression c = node("_4_c", "c", 2);
  private final NodeExpression d = node("_6_d", "d", 3);
  private final RelExpression ab = rel("_8_", a, b, 10);
  private final RelExpression bc = rel("_9_", b, c, 11);
  private final RelExpression cd = rel("_10_", c, d, 12);
  private final BoundExpression predicate =
      comparison(ExpressionType.EQUALS, prop(a, "ID"), int64("_12_1", 1));

  /**
   * Cardinalities and costs by operator identity (default 1 and 0); a flatten multiplies its
   * child's cardinality by {@link #flattenRate}, truncated as native {@code estimateFlatten} does.
   */
  private static final class Estimates implements LookupJoinEstimates {
    final Map<LogicalOperator, Long> cardinalities = new IdentityHashMap<>();
    final Map<LogicalOperator, Long> costs = new IdentityHashMap<>();
    final Map<LogicalOperator, OptionalDouble> fanouts = new IdentityHashMap<>();
    double flattenRate = 1;

    @Override
    public long cardinality(LogicalOperator plan) {
      if (plan instanceof Flatten flatten && !cardinalities.containsKey(plan)) {
        return Math.max(1, (long) (cardinality(flatten.child()) * flattenRate));
      }
      return cardinalities.getOrDefault(plan, 1L);
    }

    @Override
    public long cost(LogicalOperator plan) {
      return costs.getOrDefault(plan, 0L);
    }

    @Override
    public long hashJoinCandidateCost(
        LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
      return 0;
    }

    @Override
    public OptionalDouble extendFanoutUncertainty(Extend extend) {
      return fanouts.getOrDefault(extend, OptionalDouble.of(1));
    }
  }

  private final Estimates estimates = new Estimates();

  private LogicalOperator scan(NodeExpression node, String... properties) {
    return new ScanNodeTable(
        node,
        List.of(node.entries().getFirst().oid().value()),
        java.util.Arrays.stream(properties).map(name -> prop(node, name)).toList(),
        List.of());
  }

  private static LogicalOperator extend(
      LogicalOperator input, NodeExpression bound, NodeExpression nbr, RelExpression rel) {
    return FlattenRules.flattenChildren(
        new Extend(bound, nbr, rel, ExtendDirection.FWD, List.of(), input, List.of()));
  }

  /** {@code a} filtered to one row and extended to {@code b}, whose group stays unflat. */
  private LogicalOperator outerToB() {
    return extend(new Filter(predicate, scan(a, "ID")), a, b, ab);
  }

  private LogicalOperator innerB() {
    LogicalOperator inner = scan(b, "name");
    estimates.cardinalities.put(inner, 100L);
    return inner;
  }

  private QueryPrimaryKeyLookup lookupB(LogicalOperator outer) {
    return JoinOrderEnumerator.lookupJoin(innerB(), outer, b, estimates, Long.MAX_VALUE);
  }

  @Test
  void aSmallTrustedOuterSideFetchesTheNodesProperties() {
    LogicalOperator outer = outerToB();
    estimates.costs.put(outer, 5L);
    QueryPrimaryKeyLookup lookup = lookupB(outer);
    assertNotNull(lookup);
    assertEquals(List.of(prop(b, "name")), lookup.properties());
    assertEquals(1, lookup.tableId());
    // One probe per flat outer row: every in-scope group is flat below the lookup.
    Flatten flatten = (Flatten) lookup.child();
    assertTrue(flatten.child() == outer);
    for (int group : lookup.child().schema().groupsInScope()) {
      assertTrue(lookup.child().schema().group(group).flat());
    }
  }

  @Test
  void theFactorizedOuterCardinalityIsCappedAt1024() {
    LogicalOperator outer = outerToB();
    estimates.cardinalities.put(outer, 1024L);
    assertNotNull(JoinOrderEnumerator.lookupJoin(big(), outer, b, estimates, Long.MAX_VALUE));
    estimates.cardinalities.put(outer, 1025L);
    assertNull(JoinOrderEnumerator.lookupJoin(big(), outer, b, estimates, Long.MAX_VALUE));
  }

  @Test
  void theFlatProbeCountIsCappedAt1024AfterFlattening() {
    LogicalOperator outer = outerToB();
    estimates.cardinalities.put(outer, 512L);
    estimates.flattenRate = 2;
    assertNotNull(JoinOrderEnumerator.lookupJoin(big(), outer, b, estimates, Long.MAX_VALUE));
    // 512 factorized rows pass the first cap, but 1025 flat probes do not.
    estimates.flattenRate = 2.002;
    assertNull(JoinOrderEnumerator.lookupJoin(big(), outer, b, estimates, Long.MAX_VALUE));
  }

  /** A bare scan of {@code b} large enough that the uncertainty never decides. */
  private LogicalOperator big() {
    LogicalOperator inner = scan(b, "name");
    estimates.cardinalities.put(inner, 1L << 30);
    return inner;
  }

  @Test
  void atMostTwoExtensionsAlongOnePath() {
    LogicalOperator twoHops = extend(outerToB(), b, c, bc);
    LogicalOperator innerC = scan(c, "name");
    estimates.cardinalities.put(innerC, 100L);
    assertNotNull(JoinOrderEnumerator.lookupJoin(innerC, twoHops, c, estimates, Long.MAX_VALUE));
    LogicalOperator threeHops = extend(twoHops, c, d, cd);
    LogicalOperator innerD = scan(d, "name");
    estimates.cardinalities.put(innerD, 100L);
    assertNull(JoinOrderEnumerator.lookupJoin(innerD, threeHops, d, estimates, Long.MAX_VALUE));
  }

  @Test
  void onlyTheNativeTrustedOperatorsMayFormTheOuterSide() {
    LogicalOperator outer = outerToB();
    assertNull(lookupB(new MultiplicityReducer(outer)), "multiplicity reducer");
    assertNull(
        lookupB(FlattenRules.flattenChildren(new Distinct(List.of(b.internalId()), outer))),
        "distinct");
    LogicalOperator build = scan(b);
    LogicalOperator left =
        new HashJoin(
            List.of(b.internalId()),
            JoinType.LEFT,
            SipInfo.NONE,
            new Flatten(1, outer),
            build,
            List.of(),
            null);
    assertNull(lookupB(left), "left hash join");
    LogicalOperator inner =
        new HashJoin(
            List.of(b.internalId()),
            JoinType.INNER,
            SipInfo.NONE,
            new Flatten(1, outer),
            build,
            List.of(),
            null);
    assertNotNull(lookupB(inner), "inner hash join");
  }

  @Test
  void anExtensionWithoutDegreeStatisticsFailsClosed() {
    LogicalOperator outer = outerToB();
    estimates.fanouts.put(outer, OptionalDouble.empty());
    assertNull(lookupB(outer));
  }

  @Test
  void probesTimesTheUncertaintyMustStayBelowTheInnerCardinality() {
    LogicalOperator outer = outerToB();
    estimates.cardinalities.put(outer, 10L);
    estimates.fanouts.put(outer, OptionalDouble.of(10));
    LogicalOperator inner = scan(b, "name");
    estimates.cardinalities.put(inner, 100L);
    assertNull(JoinOrderEnumerator.lookupJoin(inner, outer, b, estimates, Long.MAX_VALUE));
    estimates.cardinalities.put(inner, 101L);
    assertNotNull(JoinOrderEnumerator.lookupJoin(inner, outer, b, estimates, Long.MAX_VALUE));
    // Uncertainties of several extensions multiply.
    LogicalOperator twoHops = extend(outer, b, c, bc);
    estimates.cardinalities.put(twoHops, 10L);
    estimates.fanouts.put(twoHops, OptionalDouble.of(2));
    LogicalOperator innerC = scan(c, "name");
    estimates.cardinalities.put(innerC, 200L);
    assertNull(JoinOrderEnumerator.lookupJoin(innerC, twoHops, c, estimates, Long.MAX_VALUE));
    estimates.cardinalities.put(innerC, 201L);
    assertNotNull(JoinOrderEnumerator.lookupJoin(innerC, twoHops, c, estimates, Long.MAX_VALUE));
  }

  @Test
  void theInnerSideMustBeABareScanOfTheJoinNodeWithPropertiesToFetch() {
    LogicalOperator outer = outerToB();
    assertNull(
        JoinOrderEnumerator.lookupJoin(scan(b), outer, b, estimates, Long.MAX_VALUE),
        "no property to fetch");
    LogicalOperator filtered =
        new Filter(
            comparison(ExpressionType.EQUALS, prop(b, "name"), int64("_13_2", 2)), scan(b, "name"));
    estimates.cardinalities.put(filtered, 100L);
    assertNull(
        JoinOrderEnumerator.lookupJoin(filtered, outer, b, estimates, Long.MAX_VALUE),
        "a filtered scan stays on the hash path");
    ScanNodeTable plain = (ScanNodeTable) scan(b, "name");
    LogicalOperator primaryKey =
        new ScanNodeTable(
            b,
            plain.tableIds(),
            plain.properties(),
            ScanNodeTableType.PRIMARY_KEY_SCAN,
            Optional.of(
                new PrimaryKeyScan(prop(b, "ID"), int64("_14_3", 3), IndexAccessMode.NATIVE)),
            List.of(),
            List.of(),
            null);
    assertNull(
        JoinOrderEnumerator.lookupJoin(primaryKey, outer, b, estimates, Long.MAX_VALUE),
        "a primary-key scan is not a bare scan");
    assertNull(
        JoinOrderEnumerator.lookupJoin(scan(c, "name"), outer, b, estimates, Long.MAX_VALUE),
        "a scan of another node");
    assertNull(
        JoinOrderEnumerator.lookupJoin(
            scan(b, "name"), new Filter(predicate, scan(a, "ID")), b, estimates, Long.MAX_VALUE),
        "an outer side without the key");
  }

  @Test
  void theCostIsTheOuterCostPlusTheProbesBelowTheMaximumCost() {
    LogicalOperator outer = outerToB();
    estimates.costs.put(outer, 5L);
    estimates.cardinalities.put(outer, 3L);
    LogicalOperator inner = big();
    assertNull(JoinOrderEnumerator.lookupJoin(inner, outer, b, estimates, 8));
    assertNotNull(JoinOrderEnumerator.lookupJoin(inner, outer, b, estimates, 9));
  }
}
