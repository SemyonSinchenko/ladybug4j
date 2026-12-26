package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.comparison;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.count;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.int64;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.rel;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LogicalOperatorSchemaTest {

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);
  private final RelExpression ab = rel("_4_", a, b, 10);

  private ScanNodeTable scanA() {
    return new ScanNodeTable(a, List.of(0L), List.of(prop(a, "name")), List.of());
  }

  /** {@code S(a) -> FLATTEN(0) -> E(b)}: a flat, b unflat in a new group. */
  private Extend extendAToB() {
    return new Extend(a, b, ab, ExtendDirection.FWD, List.of(), new Flatten(0, scanA()), List.of());
  }

  @Test
  void scanPutsTheNodeIdAndPropertiesInOneUnflatGroup() {
    Schema schema = scanA().schema();
    assertEquals(1, schema.groups().size());
    assertFalse(schema.group(0).flat());
    assertEquals(List.of(a.internalId(), prop(a, "name")), schema.expressionsInScope());
    assertEquals("a._ID a.name", scanA().printExpressions());
  }

  @Test
  void extendCreatesTheNeighbourGroupOverAFlatBoundGroup() {
    Schema schema = extendAToB().schema();
    assertEquals(2, schema.groups().size());
    assertTrue(schema.group(0).flat());
    assertFalse(schema.group(1).flat());
    assertEquals(1, schema.groupPos(b.internalId()));
    assertEquals("a-->b", extendAToB().printExpressions());
  }

  @Test
  void extendOverAnUnflatBoundGroupIsConstructibleAndNeedsAFlatten() {
    Extend unflat = new Extend(a, b, ab, ExtendDirection.FWD, List.of(), scanA(), List.of());
    assertFalse(unflat.schema().group(0).flat());
    assertEquals(Set.of(0), FlattenRules.childFlattens(unflat, 0, scanA().schema()));
    assertEquals(extendAToB(), FlattenRules.flattenChildren(unflat));
  }

  @Test
  void extendNeverRebindsANeighbour() {
    Extend first = extendAToB();
    assertThrows(
        PlannerInvariantException.class,
        () -> new Extend(a, b, ab, ExtendDirection.FWD, List.of(), first, List.of()));
  }

  @Test
  void hashJoinMergesTheBuildKeyGroupIntoTheProbeKeyGroup() {
    ScanNodeTable scanB = new ScanNodeTable(b, List.of(1L), List.of(prop(b, "name")), List.of());
    HashJoin join = new HashJoin(List.of(b.internalId()), extendAToB(), scanB, List.of());
    Schema schema = join.schema();
    assertEquals(schema.groupPos(b.internalId()), schema.groupPos(prop(b, "name")));
    // The native merge of an empty non-key payload still appends one (empty) group.
    assertEquals(3, schema.groups().size());
    assertEquals("b._ID", join.printExpressions());
  }

  @Test
  void filterRequiresAtMostOneUnflatGroup() {
    Schema extended = extendAToB().schema();
    BoundExpression predicate = comparison(ExpressionType.EQUALS, prop(a, "name"), prop(a, "name"));
    assertEquals(Set.of(), OperatorSchemas.filterFlattens(extended, predicate));
    assertEquals(extended, new Filter(predicate, extendAToB()).schema());
  }

  @Test
  void outOfScopeExpressionIsDerivedAsNativeWouldPlaceIt() {
    BoundExpression predicate = comparison(ExpressionType.EQUALS, prop(b, "ID"), int64("_9_1", 1));
    assertEquals(scanA().schema(), new Filter(predicate, scanA()).schema());
    Schema projected = new Projection(List.of(prop(b, "name")), scanA()).schema();
    assertTrue(projected.group(projected.groupPos(prop(b, "name"))).singleState());
  }

  @Test
  void distinctRequiresEveryDependentGroupFlat() {
    List<BoundExpression> keys = List.of(prop(a, "name"));
    assertEquals(Set.of(0), OperatorSchemas.distinctFlattens(scanA().schema(), keys));
    Distinct unflat = new Distinct(keys, scanA());
    Distinct distinct = new Distinct(keys, new Flatten(0, scanA()));
    assertEquals(distinct.schema(), unflat.schema());
    assertEquals(distinct, FlattenRules.flattenChildren(unflat));
  }

  @Test
  void aggregateFlattensDistinctInputsOutsideTheUnflatKeyGroup() {
    Projection projection = new Projection(List.of(b.internalId(), prop(a, "name")), extendAToB());
    var countB = count(b.internalId(), true);
    List<BoundExpression> keys = List.of(prop(a, "name"));
    // Keys live in the flat group 0, so no key group stays unflat and DISTINCT inputs may too.
    assertEquals(
        Set.of(), OperatorSchemas.aggregateFlattens(projection.schema(), keys, List.of(countB)));
    Aggregate aggregate = new Aggregate(keys, List.of(countB), projection, List.of());
    assertEquals(1, aggregate.schema().groups().size());
    assertEquals(
        "Group By [a.name, ], Aggregate [COUNT(DISTINCT b._ID), ]", aggregate.printExpressions());

    List<BoundExpression> unflatKeys = List.of(b.internalId());
    var countA = count(prop(a, "name"), true);
    assertEquals(
        Set.of(),
        OperatorSchemas.aggregateFlattens(projection.schema(), unflatKeys, List.of(countA)));
  }

  @Test
  void orderByFlattensKeysOnlyWithSeveralGroups() {
    List<BoundExpression> keys = List.of(prop(a, "name"));
    assertEquals(Set.of(), OperatorSchemas.orderByFlattens(scanA().schema(), keys));
    OrderBy single = new OrderBy(keys, List.of(true), scanA());
    assertEquals("a.name ", single.printExpressions());
    List<BoundExpression> nbrKeys = List.of(b.internalId());
    assertEquals(Set.of(1), OperatorSchemas.orderByFlattens(extendAToB().schema(), nbrKeys));
  }

  @Test
  void projectionOfAConstantGetsASingleStateGroup() {
    Projection projection = new Projection(List.of(int64("_9_1", 1)), scanA());
    Schema schema = projection.schema();
    assertEquals(2, schema.groups().size());
    assertTrue(schema.group(1).singleState());
    assertEquals(1, schema.groupPos(int64("_9_1", 1)));
  }

  @Test
  void suppliedSchemaMustMatchTheNativeRule() {
    Schema wrong = extendAToB().schema();
    assertThrows(
        PlannerInvariantException.class,
        () ->
            new ScanNodeTable(
                a,
                List.of(0L),
                List.of(),
                ScanNodeTableType.SCAN,
                Optional.empty(),
                List.of(),
                List.of(),
                wrong));
  }

  @Test
  void malformedOperatorsAreRejectedAtConstruction() {
    assertThrows(PlannerInvariantException.class, () -> new Flatten(1, scanA()));
    assertThrows(PlannerInvariantException.class, () -> new Distinct(List.of(), scanA()));
    assertThrows(
        PlannerInvariantException.class,
        () ->
            new Extend(
                b,
                a,
                ab,
                ExtendDirection.FWD,
                true,
                List.of(),
                List.of(),
                scanA(),
                List.of(),
                null));
  }

  @Test
  void flattenOfAFlatGroupDerivesAnUnchangedSchema() {
    Flatten flat = new Flatten(0, scanA());
    assertEquals(flat.schema(), new Flatten(0, flat).schema());
  }
}
