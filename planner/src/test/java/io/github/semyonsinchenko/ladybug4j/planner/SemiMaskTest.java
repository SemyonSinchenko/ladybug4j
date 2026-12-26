package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.int64;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.rel;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskKeyType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** SIP information, semi maskers, and accumulates. */
class SemiMaskTest {

  private static final BoundStatementResult NO_RESULT = new BoundStatementResult(List.of());

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);
  private final RelExpression ab = rel("_4_", a, b, 10);
  private final NodeExpression c = node("_6_c", "c", 2);
  private final RelExpression ac = rel("_8_", a, c, 11);
  private final RelExpression bc = rel("_10_", b, c, 12);

  private LogicalOperator scanB() {
    return new ScanNodeTable(b, List.of(1L), List.of(prop(b, "name")), List.of());
  }

  /** {@code S(a) -> FLATTEN -> E(b)}. */
  private LogicalOperator extendAToB() {
    LogicalOperator scanA = new ScanNodeTable(a, List.of(0L), List.of(), List.of());
    return new Extend(a, b, ab, ExtendDirection.FWD, List.of(), new Flatten(0, scanA), List.of());
  }

  private SemiMasker masker(SemiMaskTargetType target, LogicalOperator child) {
    if (target == SemiMaskTargetType.EXTEND_NBR_NODE) {
      return new SemiMasker(
          SemiMaskKeyType.NODE, b.internalId(), List.of(1L), List.of(ab.uniqueName()), child);
    }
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
  void extendNeighbourTargetsAreOnlyTheNamedExtensions() {
    HashJoin join =
        join(
            SipInfo.BUILD_TO_PROBE,
            extendAToB(),
            new SemiMasker(
                SemiMaskKeyType.NODE, b.internalId(), List.of(1L), List.of("_other_"), scanB()));
    assertEquals(List.of(), SemiMaskTargets.resolve(new LogicalPlan(join, NO_RESULT), 4));
    assertRejectedEverywhere(join);
    assertThrows(
        PlannerInvariantException.class,
        () ->
            new SemiMasker(
                SemiMaskKeyType.NODE,
                SemiMaskTargetType.EXTEND_NBR_NODE,
                b.internalId(),
                List.of(1L),
                scanB()));
    assertThrows(
        PlannerInvariantException.class,
        () ->
            new SemiMasker(
                SemiMaskKeyType.NODE,
                SemiMaskTargetType.SCAN_NODE,
                b.internalId(),
                List.of(1L),
                List.of(ab.uniqueName()),
                scanB(),
                null));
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
    assertUnsupported(
        join(
            SipInfo.BUILD_TO_PROBE,
            scanB(),
            masker(SemiMaskTargetType.GDS_GRAPH_NODE, extendAToB())),
        SemiMaskTargetType.GDS_GRAPH_NODE.name());
    SipInfo forced =
        new SipInfo(
            SemiMaskPosition.ON_BUILD,
            SipDependency.BUILD_DEPENDS_ON_PROBE,
            SipDirection.FORCE_BUILD_TO_PROBE);
    assertUnsupported(
        join(forced, scanB(), masker(SemiMaskTargetType.SCAN_NODE, extendAToB())), "forced");
  }

  @Test
  void optionalAccumulate() {
    LogicalOperator optional = new Accumulate(AccumulateType.OPTIONAL_, scanB());
    for (Checkpoint checkpoint : Checkpoint.values()) {
      assertDoesNotThrow(() -> validate(optional, checkpoint), checkpoint.name());
    }
    assertTrue(new LogicalPlan(optional, NO_RESULT).explain().contains("accumulate: OPTIONAL_"));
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
    // A hash-join PROHIBIT comes from filter push-down, an optimizer pass.
    assertThrows(
        PlannerInvariantException.class, () -> validate(prohibited, Checkpoint.PLANNER_OUTPUT));
  }

  /**
   * Scenario "Optional match accumulates are planner output", rejection half: a {@code REGULAR}
   * accumulate is planner output only as the probe child of a left join. The same accumulate as a
   * plan root, as an inner join's probe, or as a left join's build passes the factorized checkpoint
   * and is rejected at the planner-output checkpoint.
   */
  @Test
  void plannerOutputRejectsARegularAccumulateOutsideTheOptionalPositions() {
    LogicalOperator correlatedLeg =
        FlattenRules.flattenChildren(
            new HashJoin(
                List.of(b.internalId()),
                JoinType.LEFT,
                SipInfo.NONE,
                new Accumulate(AccumulateType.REGULAR, scanB()),
                extendAToB(),
                List.of(),
                null));
    assertDoesNotThrow(() -> validate(correlatedLeg, Checkpoint.PLANNER_OUTPUT));
    List<LogicalOperator> elsewhere =
        List.of(
            new Accumulate(AccumulateType.REGULAR, scanB()),
            FlattenRules.flattenChildren(
                join(SipInfo.NONE, new Accumulate(AccumulateType.REGULAR, scanB()), extendAToB())),
            FlattenRules.flattenChildren(
                new HashJoin(
                    List.of(b.internalId()),
                    JoinType.LEFT,
                    SipInfo.NONE,
                    scanB(),
                    new Accumulate(AccumulateType.REGULAR, extendAToB()),
                    List.of(),
                    null)));
    for (LogicalOperator root : elsewhere) {
      String explain = new LogicalPlan(root, NO_RESULT).explain();
      assertDoesNotThrow(() -> validate(root, Checkpoint.FACTORIZED), explain);
      PlannerInvariantException failure =
          assertThrows(
              PlannerInvariantException.class,
              () -> validate(root, Checkpoint.PLANNER_OUTPUT),
              explain);
      assertTrue(
          failure.getMessage().contains("ACCUMULATE: rewrite-only shape in planner output"),
          failure.getMessage());
    }
  }

  @Test
  void plannerOutputAdmitsTheNativePlannerProhibitions() {
    SipInfo probeToBuildProhibited =
        new SipInfo(
            SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD, SipDependency.NONE, SipDirection.NONE);
    LogicalOperator join = join(probeToBuildProhibited, new Flatten(0, scanB()), extendAToB());
    assertDoesNotThrow(() -> validate(join, Checkpoint.PLANNER_OUTPUT));
    SipInfo prohibited =
        new SipInfo(SemiMaskPosition.PROHIBIT, SipDependency.NONE, SipDirection.NONE);
    assertDoesNotThrow(
        () -> validate(intersect(prohibited, intersectProbe()), Checkpoint.PLANNER_OUTPUT));
    assertThrows(
        PlannerInvariantException.class,
        () ->
            validate(
                intersect(probeToBuildProhibited, intersectProbe()), Checkpoint.PLANNER_OUTPUT));
  }

  /** {@code S(a) -> FLATTEN -> E(b) -> FLATTEN}: binds both intersection keys flat. */
  private LogicalOperator intersectProbe() {
    return new Flatten(1, extendAToB());
  }

  /** {@code S(key) -> FLATTEN -> E(c)}: one adjacency list into the intersection node. */
  private LogicalOperator intersectBuild(NodeExpression key, RelExpression rel) {
    LogicalOperator scan =
        new ScanNodeTable(
            key, List.of(key.entries().getFirst().oid().value()), List.of(), List.of());
    return new Extend(key, c, rel, ExtendDirection.FWD, List.of(), new Flatten(0, scan), List.of());
  }

  private LogicalOperator intersect(SipInfo sip, LogicalOperator probe) {
    return new Intersect(
        c.internalId(),
        List.of(a.internalId(), b.internalId()),
        sip,
        probe,
        List.of(intersectBuild(a, ac), intersectBuild(b, bc)),
        null);
  }

  @Test
  void intersectSipIsProbeToBuildAcrossItsBuilds() {
    SemiMasker masker =
        new SemiMasker(
            SemiMaskKeyType.NODE,
            SemiMaskTargetType.SCAN_NODE,
            a.internalId(),
            List.of(0L),
            Factorization.strip(intersectProbe()));
    LogicalOperator stripped =
        Factorization.strip(
            intersect(SipInfo.PROBE_TO_BUILD, new Accumulate(AccumulateType.REGULAR, masker)));
    assertDoesNotThrow(() -> validate(stripped, Checkpoint.FLATTEN_FREE));
    // Native factorization runs after SIP: the probe key groups are flattened above the
    // accumulate, which re-groups its child's expressions.
    Intersect valid = (Intersect) Factorization.reconstruct(stripped);
    assertTrue(valid.probe() instanceof Flatten, valid.probe().type().name());
    LogicalPlan plan = new LogicalPlan(valid, NO_RESULT);
    for (Checkpoint checkpoint : List.of(Checkpoint.FACTORIZED, Checkpoint.PHYSICAL_MAPPING)) {
      assertDoesNotThrow(() -> validate(valid, checkpoint));
    }
    int maskerId = 0;
    while (!(plan.operator(maskerId) instanceof SemiMasker)) {
      maskerId++;
    }
    List<Integer> targets = SemiMaskTargets.resolve(plan, maskerId);
    assertEquals(1, targets.size());
    int target = targets.getFirst();
    assertEquals(a, ((ScanNodeTable) plan.operator(target)).node());
    // The scan of a in the first build, not the one on the probe side.
    assertTrue(target > plan.operatorId(valid.builds().get(0)), plan.explain());
    assertTrue(target < plan.operatorId(valid.builds().get(1)), plan.explain());
    assertRejectedEverywhere(intersect(SipInfo.PROBE_TO_BUILD, intersectProbe()));
    assertRejectedEverywhere(intersect(SipInfo.BUILD_TO_PROBE, intersectProbe()));
  }

  @Test
  void primaryKeyScansAreNeverMaskTargets() {
    ScanNodeTable primaryKeyScan =
        new ScanNodeTable(
            b,
            List.of(1L),
            List.of(),
            ScanNodeTableType.PRIMARY_KEY_SCAN,
            Optional.of(
                new PrimaryKeyScan(prop(b, "ID"), int64("_9_1", 1), IndexAccessMode.NATIVE)),
            List.of(),
            List.of(),
            null);
    HashJoin join =
        join(
            SipInfo.BUILD_TO_PROBE,
            primaryKeyScan,
            masker(SemiMaskTargetType.SCAN_NODE, extendAToB()));
    assertEquals(List.of(), SemiMaskTargets.resolve(new LogicalPlan(join, NO_RESULT), 2));
    assertRejectedEverywhere(join);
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

  // Recursive targets.

  private final NodeExpression n = node("_12_n", "n", 2);
  private final io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression nodePredicate =
      TestExpressions.comparison(
          io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType.GREATER_THAN,
          prop(n, "ID"),
          int64("_14_", 1));
  private final RelExpression recursive =
      TestExpressions.recursiveRel("_4_", a, b, n, 10, 1, 2, PathSemantic.WALK);
  private final RelExpression recursiveWithNodePredicate =
      TestExpressions.recursiveRel("_4_", a, b, n, 10, 1, 2, PathSemantic.WALK, nodePredicate);

  private LogicalOperator scanA() {
    return new ScanNodeTable(a, List.of(0L), List.of(), List.of());
  }

  private RecursiveExtend recursiveExtend(boolean inputMasked, boolean outputMasked) {
    return new RecursiveExtend(
        a,
        b,
        recursive,
        ExtendDirection.FWD,
        Optional.empty(),
        OptionalLong.empty(),
        inputMasked,
        outputMasked);
  }

  @Test
  void recursiveInputNodeTargetsAreResolved() {
    RecursiveExtend extend = recursiveExtend(true, false);
    SemiMasker masker =
        new SemiMasker(
            SemiMaskKeyType.NODE,
            SemiMaskTargetType.RECURSIVE_EXTEND_INPUT_NODE,
            a.internalId(),
            List.of(0L),
            scanA());
    HashJoin join =
        new HashJoin(
            List.of(a.internalId()),
            JoinType.INNER,
            SipInfo.BUILD_TO_PROBE,
            extend,
            masker,
            List.of(),
            null);
    LogicalPlan plan = new LogicalPlan(join, NO_RESULT);
    assertDoesNotThrow(() -> validate(join, Checkpoint.PHYSICAL_MAPPING));
    assertEquals(List.of(1), SemiMaskTargets.resolve(plan, 2));
    assertTrue(plan.explain().contains("INPUT_MASKED"), plan.explain());
  }

  @Test
  void recursiveOutputNodeTargetsAreResolved() {
    RecursiveExtend extend = recursiveExtend(false, true);
    SemiMasker masker =
        new SemiMasker(
            SemiMaskKeyType.NODE,
            SemiMaskTargetType.RECURSIVE_EXTEND_OUTPUT_NODE,
            b.internalId(),
            List.of(1L),
            scanB());
    HashJoin join =
        new HashJoin(
            List.of(b.internalId()),
            JoinType.INNER,
            SipInfo.BUILD_TO_PROBE,
            extend,
            masker,
            List.of(),
            null);
    LogicalPlan plan = new LogicalPlan(join, NO_RESULT);
    assertDoesNotThrow(() -> validate(join, Checkpoint.PHYSICAL_MAPPING));
    assertEquals(List.of(1), SemiMaskTargets.resolve(plan, 2));
    assertTrue(plan.explain().contains("OUTPUT_MASKED"), plan.explain());
  }

  @Test
  void pathNodeMaskerTargetsItsOwningRecursiveExtend() {
    ScanNodeTable scan = new ScanNodeTable(n, List.of(2L), List.of(prop(n, "ID")), List.of());
    Filter filter = new Filter(nodePredicate, scan);
    SemiMasker masker =
        new SemiMasker(
            SemiMaskKeyType.NODE,
            SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE,
            n.internalId(),
            List.of(2L),
            filter);
    RecursiveExtend extend =
        new RecursiveExtend(
            a,
            b,
            recursiveWithNodePredicate,
            ExtendDirection.FWD,
            Optional.of(masker),
            OptionalLong.empty(),
            false,
            false);
    LogicalPlan plan = new LogicalPlan(extend, NO_RESULT);
    assertDoesNotThrow(() -> validate(extend, Checkpoint.PHYSICAL_MAPPING));
    assertDoesNotThrow(() -> validate(extend, Checkpoint.PLANNER_OUTPUT));
    assertEquals(List.of(0), SemiMaskTargets.resolve(plan, 1));
    assertTrue(plan.explain().contains("PATH_NODE"), plan.explain());
  }

  @Test
  void pathNodeMaskerOutsideAnExtendIsRejected() {
    ScanNodeTable scan = new ScanNodeTable(n, List.of(2L), List.of(prop(n, "ID")), List.of());
    SemiMasker masker =
        new SemiMasker(
            SemiMaskKeyType.NODE,
            SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE,
            n.internalId(),
            List.of(2L),
            scan);
    assertRejectedEverywhere(masker);
  }

  @Test
  void recursiveMaskerWithoutATargetIsRejected() {
    RecursiveExtend extend = recursiveExtend(false, false);
    SemiMasker masker =
        new SemiMasker(
            SemiMaskKeyType.NODE,
            SemiMaskTargetType.RECURSIVE_EXTEND_INPUT_NODE,
            a.internalId(),
            List.of(0L),
            scanA());
    HashJoin join =
        new HashJoin(
            List.of(a.internalId()),
            JoinType.INNER,
            SipInfo.BUILD_TO_PROBE,
            new ScanNodeTable(b, List.of(1L), List.of(), List.of()),
            masker,
            List.of(),
            null);
    assertRejectedEverywhere(join);
    // A masker that resolves to the extend but whose flag is not set is rejected too.
    HashJoin wrongFlag =
        new HashJoin(
            List.of(a.internalId()),
            JoinType.INNER,
            SipInfo.BUILD_TO_PROBE,
            extend,
            masker,
            List.of(),
            null);
    assertRejectedEverywhere(wrongFlag);
  }

  private static void assertUnsupported(LogicalOperator root, String detail) {
    for (Checkpoint checkpoint : Checkpoint.values()) {
      UnsupportedFeatureException e =
          assertThrows(UnsupportedFeatureException.class, () -> validate(root, checkpoint));
      assertTrue(e.getMessage().contains(detail), e.getMessage());
    }
  }
}
