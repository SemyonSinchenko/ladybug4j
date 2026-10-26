package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.rel;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import java.util.List;
import org.junit.jupiter.api.Test;

/** SIP information, semi maskers, and accumulates (design D6). */
class SemiMaskTest {

  private static final BoundStatementResult NO_RESULT = new BoundStatementResult(List.of());

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);
  private final RelExpression ab = rel("_4_", a, b, 10);

  private LogicalOperator scanB() {
    return new ScanNodeTable(b, List.of(1L), List.of(prop(b, "name")), List.of());
  }

  /** {@code S(a) -> FLATTEN -> E(b)}. */
  private LogicalOperator extendAToB() {
    LogicalOperator scanA = new ScanNodeTable(a, List.of(0L), List.of(), List.of());
    return new Extend(a, b, ab, ExtendDirection.FWD, List.of(), new Flatten(0, scanA), List.of());
  }

  private SemiMasker masker(SemiMaskTargetType target, LogicalOperator child) {
    return new SemiMasker(SemiMaskKeyType.NODE, target, b.internalId(), List.of(1L), child);
  }

  private HashJoin join(SipInfo sip, LogicalOperator probe, LogicalOperator build) {
    return new HashJoin(
        List.of(b.internalId()), JoinType.INNER, sip, probe, build, List.of(), null);
  }

  /**
   * Build-to-probe: the extension's {@code b} IDs mask the probe-side scan of {@code b}. The build
   * is not unique per key, so the probe key group is flat.
   */
  private HashJoin buildToProbe() {
    return join(
        SipInfo.BUILD_TO_PROBE,
        new Flatten(0, scanB()),
        masker(SemiMaskTargetType.SCAN_NODE, extendAToB()));
  }

  /** Probe-to-build: the accumulated extension's {@code b} IDs mask the build-side scan. */
  private HashJoin probeToBuild() {
    return join(
        SipInfo.PROBE_TO_BUILD,
        new Accumulate(AccumulateType.REGULAR, masker(SemiMaskTargetType.SCAN_NODE, extendAToB())),
        scanB());
  }

  private static void validate(LogicalOperator root, Checkpoint checkpoint) {
    PlanValidator.validateOperators(new LogicalPlan(root, NO_RESULT), checkpoint);
  }

  private static void assertRejectedEverywhere(LogicalOperator root) {
    for (Checkpoint checkpoint : Checkpoint.values()) {
      assertThrows(
          PlannerInvariantException.class, () -> validate(root, checkpoint), checkpoint.name());
    }
  }

  @Test
  void buildToProbeShapeIsValidAndResolvesItsTarget() {
    HashJoin join = buildToProbe();
    LogicalPlan plan = new LogicalPlan(join, NO_RESULT);
    assertDoesNotThrow(() -> validate(join, Checkpoint.PHYSICAL_MAPPING));
    assertDoesNotThrow(() -> validate(join, Checkpoint.FACTORIZED));
    // #0 HASH_JOIN, #1 FLATTEN, #2 S(b), #3 SEMI_MASKER, #4 E(b), #5 FLATTEN, #6 S(a).
    assertEquals(List.of(2), SemiMaskTargets.resolve(plan, 3));
    String explain = plan.explain();
    assertTrue(
        explain.contains(
            "  sip: position=ON_BUILD dependency=BUILD_DEPENDS_ON_PROBE"
                + " direction=BUILD_TO_PROBE\n"),
        explain);
    assertTrue(explain.contains("#3 SEMI_MASKER[b._ID]\n"), explain);
    assertEquals("HJ(b._ID){S(b)}{E(b)S(a)}", plan.encodeJoin());
  }

  @Test
  void probeToBuildShapeIsValidAndTargetsTheBuildSide() {
    HashJoin join = probeToBuild();
    LogicalPlan plan = new LogicalPlan(join, NO_RESULT);
    assertDoesNotThrow(() -> validate(join, Checkpoint.PHYSICAL_MAPPING));
    // #0 HASH_JOIN, #1 ACCUMULATE, #2 SEMI_MASKER, #3 E(b), #4 FLATTEN, #5 S(a), #6 S(b).
    assertEquals(List.of(6), SemiMaskTargets.resolve(plan, 2));
    assertEquals(
        join.probe().children().getFirst().schema().expressionsInScope(),
        join.probe().schema().expressionsInScope());
  }

  @Test
  void extendNeighbourTargetsAreExtensionsOfTheKeyNode() {
    HashJoin join =
        join(
            SipInfo.BUILD_TO_PROBE,
            extendAToB(),
            masker(SemiMaskTargetType.EXTEND_NBR_NODE, scanB()));
    assertDoesNotThrow(() -> validate(join, Checkpoint.PHYSICAL_MAPPING));
    assertEquals(List.of(1), SemiMaskTargets.resolve(new LogicalPlan(join, NO_RESULT), 4));
  }

  @Test
  void sipWithoutItsMaskerIsRejected() {
    assertRejectedEverywhere(join(SipInfo.BUILD_TO_PROBE, scanB(), extendAToB()));
    assertRejectedEverywhere(
        join(
            SipInfo.PROBE_TO_BUILD, new Accumulate(AccumulateType.REGULAR, extendAToB()), scanB()));
  }

  @Test
  void maskerOnTheWrongSideOrWithoutAJoinIsRejected() {
    assertRejectedEverywhere(
        join(SipInfo.NONE, scanB(), masker(SemiMaskTargetType.SCAN_NODE, extendAToB())));
    assertRejectedEverywhere(masker(SemiMaskTargetType.SCAN_NODE, extendAToB()));
  }

  @Test
  void maskerWithoutTargetIsRejected() {
    // The probe side binds b by extension only, so no scan of b is there to mask.
    HashJoin join =
        join(SipInfo.BUILD_TO_PROBE, extendAToB(), masker(SemiMaskTargetType.SCAN_NODE, scanB()));
    assertEquals(List.of(), SemiMaskTargets.resolve(new LogicalPlan(join, NO_RESULT), 4));
    assertRejectedEverywhere(join);
  }

  @Test
  void unsupportedKeyAndTargetKindsFailAsUnsupported() {
    for (SemiMaskKeyType key : List.of(SemiMaskKeyType.PATH, SemiMaskKeyType.NODE_ID_LIST)) {
      HashJoin join =
          join(
              SipInfo.BUILD_TO_PROBE,
              scanB(),
              new SemiMasker(
                  key, SemiMaskTargetType.SCAN_NODE, b.internalId(), List.of(1L), extendAToB()));
      assertUnsupported(join, key.name());
    }
    for (SemiMaskTargetType target :
        List.of(
            SemiMaskTargetType.RECURSIVE_EXTEND_INPUT_NODE,
            SemiMaskTargetType.RECURSIVE_EXTEND_OUTPUT_NODE,
            SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE,
            SemiMaskTargetType.GDS_GRAPH_NODE)) {
      assertUnsupported(
          join(SipInfo.BUILD_TO_PROBE, scanB(), masker(target, extendAToB())), target.name());
    }
    SipInfo forced =
        new SipInfo(
            SemiMaskPosition.ON_BUILD,
            SipDependency.BUILD_DEPENDS_ON_PROBE,
            SipDirection.FORCE_BUILD_TO_PROBE);
    assertUnsupported(
        join(forced, scanB(), masker(SemiMaskTargetType.SCAN_NODE, extendAToB())), "forced");
  }

  @Test
  void optionalAccumulateFailsAsOptionalMatch() {
    HashJoin join =
        join(
            SipInfo.PROBE_TO_BUILD,
            new Accumulate(
                AccumulateType.OPTIONAL_, masker(SemiMaskTargetType.SCAN_NODE, extendAToB())),
            scanB());
    assertUnsupported(join, "optional match");
  }

  @Test
  void plannerOutputRejectsEveryRewriteShape() {
    assertThrows(
        PlannerInvariantException.class, () -> validate(buildToProbe(), Checkpoint.PLANNER_OUTPUT));
    assertThrows(
        PlannerInvariantException.class, () -> validate(probeToBuild(), Checkpoint.PLANNER_OUTPUT));
    LogicalOperator prohibited =
        join(
            new SipInfo(SemiMaskPosition.PROHIBIT, SipDependency.NONE, SipDirection.NONE),
            new Flatten(0, scanB()),
            extendAToB());
    assertDoesNotThrow(() -> validate(prohibited, Checkpoint.FACTORIZED));
    assertThrows(
        PlannerInvariantException.class, () -> validate(prohibited, Checkpoint.PLANNER_OUTPUT));
  }

  @Test
  void maskerTablesMustMatchTheTargets() {
    HashJoin join =
        join(
            SipInfo.BUILD_TO_PROBE,
            scanB(),
            new SemiMasker(
                SemiMaskKeyType.NODE,
                SemiMaskTargetType.SCAN_NODE,
                b.internalId(),
                List.of(0L),
                extendAToB()));
    assertRejectedEverywhere(join);
  }

  private static void assertUnsupported(LogicalOperator root, String detail) {
    for (Checkpoint checkpoint : Checkpoint.values()) {
      UnsupportedFeatureException e =
          assertThrows(UnsupportedFeatureException.class, () -> validate(root, checkpoint));
      assertTrue(e.getMessage().contains(detail), e.getMessage());
    }
  }
}
