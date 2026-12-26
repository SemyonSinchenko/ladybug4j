package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.comparison;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.int64;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.rel;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The logical primary-key lookup join: native {@code LogicalQueryPrimaryKeyLookup}'s schema,
 * flatten rule, validator rules, and native {@code LKP(...)} encoding.
 */
class QueryPrimaryKeyLookupTest {

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);
  private final RelExpression ab = rel("_4_", a, b, 10);
  private final QueryGraph graph = new QueryGraph(List.of(a, b), List.of(ab));
  private final BoundExpression predicate =
      comparison(ExpressionType.EQUALS, prop(a, "ID"), int64("_6_1", 1));

  /** {@code Filter(a.ID = 1)} over a scan of {@code a}, extended to {@code b}: b is unflat. */
  private LogicalOperator outer() {
    LogicalOperator scan =
        new Filter(predicate, new ScanNodeTable(a, List.of(0L), List.of(prop(a, "ID")), List.of()));
    return new Extend(a, b, ab, ExtendDirection.FWD, List.of(), new Flatten(0, scan), List.of());
  }

  private QueryPrimaryKeyLookup lookup(LogicalOperator child) {
    return new QueryPrimaryKeyLookup(b, 1, List.of(prop(b, "name")), child);
  }

  @Test
  void theNodeIdAndPropertiesJoinTheKeysGroup() {
    LogicalOperator outer = new Flatten(1, outer());
    QueryPrimaryKeyLookup lookup = lookup(outer);
    Schema schema = lookup.schema();
    int keyGroup = outer.schema().groupPos(b.internalId());
    assertEquals(keyGroup, schema.groupPos(prop(b, "name")));
    assertEquals(outer.schema().groups().size(), schema.groups().size());
    assertEquals(List.of(b.internalId(), prop(b, "name")), schema.group(keyGroup).expressions());
    assertEquals(LogicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP, lookup.type());
    assertSame(b.internalId(), lookup.key());
    assertSame(lookup, lookup.withChildren(List.of(outer)));
  }

  @Test
  void malformedLookupsFailAtConstruction() {
    LogicalOperator outer = new Flatten(1, outer());
    assertThrows(
        PlannerInvariantException.class,
        () -> new QueryPrimaryKeyLookup(b, 1, List.of(), outer),
        "no property to fetch");
    assertThrows(
        PlannerInvariantException.class,
        () -> new QueryPrimaryKeyLookup(b, 7, List.of(prop(b, "name")), outer),
        "another table");
    assertThrows(
        PlannerInvariantException.class,
        () -> new QueryPrimaryKeyLookup(b, 1, List.of(prop(a, "name")), outer),
        "another variable's property");
    assertThrows(
        PlannerInvariantException.class,
        () -> new QueryPrimaryKeyLookup(b, 1, List.of(b.internalId()), outer),
        "the internal ID");
    LogicalOperator unbound = new ScanNodeTable(a, List.of(0L), List.of(prop(a, "ID")), List.of());
    assertThrows(PlannerInvariantException.class, () -> lookup(unbound), "an unbound key");
  }

  @Test
  void aFlatKeyedLookupCoversItsGraphAtEveryCheckpoint() {
    LogicalOperator plan = lookup(new Flatten(1, outer()));
    assertTrue(PlanValidator.REPRESENTABLE.contains(LogicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP));
    assertDoesNotThrow(() -> PlanValidator.validateGraphPlan(plan, graph, List.of(predicate)));
    for (Checkpoint checkpoint : Checkpoint.values()) {
      if (checkpoint != Checkpoint.FLATTEN_FREE) {
        assertDoesNotThrow(() -> validate(plan, checkpoint), checkpoint.name());
      }
    }
    assertDoesNotThrow(() -> validate(Factorization.strip(plan), Checkpoint.FLATTEN_FREE));
  }

  @Test
  void anUnflatKeyIsRejectedWhereFlatnessIsChecked() {
    LogicalOperator plan = lookup(outer());
    PlannerInvariantException e =
        assertThrows(PlannerInvariantException.class, () -> validate(plan, Checkpoint.FACTORIZED));
    assertTrue(e.getMessage().contains("operator #0 QUERY_PRIMARY_KEY_LOOKUP"), e.getMessage());
    assertTrue(e.getMessage().contains("requires flat factorization groups [1]"), e.getMessage());
    assertDoesNotThrow(() -> validate(Factorization.strip(plan), Checkpoint.FLATTEN_FREE));
  }

  @Test
  void factorizationReconstructionFlattensOnlyTheKeysGroup() {
    // The planner flattens every group below a lookup; reconstruction, like native
    // FactorizationRewriter, flattens only the key's group.
    LogicalOperator plan = lookup(new Flatten(1, outer()));
    LogicalOperator reconstructed = Factorization.reconstruct(Factorization.strip(plan));
    QueryPrimaryKeyLookup lookup = (QueryPrimaryKeyLookup) reconstructed;
    Flatten flatten = (Flatten) lookup.child();
    assertEquals(1, flatten.groupPos());
    assertTrue(flatten.child() instanceof Extend);
  }

  @Test
  void fetchingAPropertyTheOuterSideBindsIsRejected() {
    LogicalOperator bScan = new ScanNodeTable(b, List.of(1L), List.of(prop(b, "name")), List.of());
    LogicalOperator plan = lookup(bScan);
    PlannerInvariantException e =
        assertThrows(PlannerInvariantException.class, () -> validate(plan, Checkpoint.FACTORIZED));
    assertTrue(e.getMessage().contains("already binds"), e.getMessage());
  }

  @Test
  void encodingAndExplainFollowNative() {
    LogicalPlan plan = new LogicalPlan(lookup(new Flatten(1, outer())), NO_RESULT);
    assertEquals("LKP(" + b.internalId().render() + ")E(b)Filter()S(a)", plan.encodeJoin());
    String explain = plan.explain();
    assertTrue(
        explain.startsWith("#0 QUERY_PRIMARY_KEY_LOOKUP[" + b.internalId().render() + "]\n"),
        explain);
    assertTrue(explain.contains("g1(flat){_2_b._ID,_2_b.name}"), explain);
  }

  private static final BoundStatementResult NO_RESULT = new BoundStatementResult(List.of());

  private static void validate(LogicalOperator root, Checkpoint checkpoint) {
    PlanValidator.validateOperators(new LogicalPlan(root, NO_RESULT), checkpoint);
  }
}
