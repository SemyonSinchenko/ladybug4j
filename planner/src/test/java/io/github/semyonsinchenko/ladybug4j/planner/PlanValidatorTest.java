package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.comparison;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.exists;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.int64;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.rel;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.PrimaryKeyLookupCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlanEstimates;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PushedPredicate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class PlanValidatorTest {

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);
  private final RelExpression ab = rel("_4_", a, b, 10);
  private final QueryGraph graph = new QueryGraph(List.of(a, b), List.of(ab));
  private final BoundExpression predicate =
      comparison(ExpressionType.EQUALS, prop(a, "ID"), int64("_6_1", 1));

  private LogicalOperator scanA() {
    return new Filter(
        predicate, new ScanNodeTable(a, List.of(0L), List.of(prop(a, "ID")), List.of()));
  }

  private LogicalOperator extended(LogicalOperator input) {
    return new Extend(a, b, ab, ExtendDirection.FWD, List.of(), new Flatten(0, input), List.of());
  }

  @Test
  void completePlanIsAccepted() {
    assertDoesNotThrow(
        () -> PlanValidator.validateGraphPlan(extended(scanA()), graph, List.of(predicate)));
  }

  @Test
  void missingRelationshipIsRejected() {
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validateGraphPlan(scanA(), graph, List.of(predicate)));
  }

  @Test
  void duplicatedConjunctIsRejected() {
    LogicalOperator twice = new Filter(predicate, extended(scanA()));
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validateGraphPlan(twice, graph, List.of(predicate)));
  }

  @Test
  void droppedConjunctIsRejected() {
    LogicalOperator unfiltered =
        extended(new ScanNodeTable(a, List.of(0L), List.of(prop(a, "ID")), List.of()));
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validateGraphPlan(unfiltered, graph, List.of(predicate)));
  }

  // Checkpoints.

  private static final BoundStatementResult NO_RESULT = new BoundStatementResult(List.of());

  private static final List<Checkpoint> REWRITE_CHECKPOINTS =
      List.of(Checkpoint.FLATTEN_FREE, Checkpoint.FACTORIZED, Checkpoint.PHYSICAL_MAPPING);

  private static void validate(LogicalOperator root, Checkpoint checkpoint) {
    PlanValidator.validateOperators(new LogicalPlan(root, NO_RESULT), checkpoint);
  }

  /** Validation fails at {@code checkpoint}, naming it and the operator ID. */
  private static void assertRejected(LogicalOperator root, Checkpoint checkpoint, int id) {
    PlannerInvariantException e =
        assertThrows(PlannerInvariantException.class, () -> validate(root, checkpoint));
    assertTrue(
        e.getMessage().startsWith(checkpoint + " checkpoint, operator #" + id + " "),
        e.getMessage());
  }

  @Test
  void outOfScopeExpressionIsRejectedAtEveryCheckpoint() {
    BoundExpression foreign = comparison(ExpressionType.EQUALS, prop(b, "ID"), int64("_9_1", 1));
    LogicalOperator filter =
        new Filter(foreign, new ScanNodeTable(a, List.of(0L), List.of(), List.of()));
    for (Checkpoint checkpoint : Checkpoint.values()) {
      assertRejected(filter, checkpoint, 0);
    }
  }

  @Test
  void unflatInputIsConstructibleButOnlyFlattenFreeAcceptsIt() {
    LogicalOperator unflat =
        new Extend(a, b, ab, ExtendDirection.FWD, List.of(), scanA(), List.of());
    Distinct distinct = new Distinct(List.of(b.internalId()), unflat);
    assertEquals(1, distinct.schema().groups().size());
    assertDoesNotThrow(() -> validate(distinct, Checkpoint.FLATTEN_FREE));
    for (Checkpoint checkpoint :
        List.of(Checkpoint.PLANNER_OUTPUT, Checkpoint.FACTORIZED, Checkpoint.PHYSICAL_MAPPING)) {
      assertRejected(distinct, checkpoint, 0);
    }
  }

  @Test
  void aggregateAndDistinctPayloadsMustBeInTheChildScope() {
    // The child binds only a; b's property cannot ride along as a payload of a's key.
    BoundExpression inScope = prop(a, "ID");
    BoundExpression foreign = prop(b, "ID");
    List<BoundExpression> keys = List.of(a.internalId());
    for (Checkpoint checkpoint : Checkpoint.values()) {
      // Only flatten-free plans may feed a blocking operator an unflat group.
      LogicalOperator child =
          checkpoint == Checkpoint.FLATTEN_FREE ? scanA() : new Flatten(0, scanA());
      LogicalOperator validAggregate =
          new Aggregate(
              keys,
              List.of(inScope),
              List.of(TestExpressions.count(inScope, false)),
              child,
              List.of());
      LogicalOperator validDistinct = new Distinct(keys, List.of(inScope), child);
      assertDoesNotThrow(() -> validate(validAggregate, checkpoint), checkpoint.name());
      assertDoesNotThrow(() -> validate(validDistinct, checkpoint), checkpoint.name());

      LogicalOperator aggregate =
          new Aggregate(
              keys,
              List.of(foreign),
              List.of(TestExpressions.count(inScope, false)),
              child,
              List.of());
      LogicalOperator distinct = new Distinct(keys, List.of(foreign), child);
      for (LogicalOperator root : List.of(aggregate, distinct)) {
        PlannerInvariantException e =
            assertThrows(PlannerInvariantException.class, () -> validate(root, checkpoint));
        assertEquals(
            checkpoint
                + " checkpoint, operator #0 "
                + root.type()
                + ": consumes "
                + foreign.uniqueName()
                + " outside its input scope",
            e.getMessage());
      }
    }
  }

  @Test
  void flattensAreRejectedInFlattenFreePlansAndWhenRedundant() {
    LogicalOperator flat = new Flatten(0, scanA());
    assertRejected(flat, Checkpoint.FLATTEN_FREE, 0);
    assertDoesNotThrow(() -> validate(flat, Checkpoint.FACTORIZED));
    LogicalOperator redundant = new Flatten(0, flat);
    for (Checkpoint checkpoint : Checkpoint.values()) {
      assertRejected(redundant, checkpoint, 0);
    }
  }

  private SubqueryExpression existsAB() {
    return exists("_6_EXISTS { MATCH (a)-->(b) }", "EXISTS { MATCH (a)-->(b) }", graph);
  }

  @Test
  void markJoinIsPrintableAndValid() {
    LogicalOperator nbrScan = new ScanNodeTable(b, List.of(1L), List.of(), List.of());
    LogicalOperator mark =
        FlattenRules.flattenChildren(
            new HashJoin(
                List.of(b.internalId()),
                List.of(),
                JoinType.MARK,
                existsAB(),
                SipInfo.NONE,
                extended(scanA()),
                nbrScan,
                List.of(),
                null));
    String explain = new LogicalPlan(mark, NO_RESULT).explain();
    assertTrue(explain.startsWith("#0 HASH_JOIN[b._ID]\n"), explain);
    assertTrue(explain.contains("  join: MARK\n"), explain);
    assertTrue(explain.contains("  mark: EXISTS { MATCH (a)-->(b) }\n"), explain);
    LogicalOperator flattenFree = Factorization.strip(mark);
    for (Checkpoint checkpoint : Checkpoint.values()) {
      LogicalOperator validated = checkpoint == Checkpoint.FLATTEN_FREE ? flattenFree : mark;
      assertDoesNotThrow(() -> validate(validated, checkpoint), checkpoint.name());
    }
  }

  @Test
  void markSchemaAddsOnlyTheMarkInTheFirstProbeKeyGroup() {
    LogicalOperator probe = extended(scanA());
    LogicalOperator build = extended(scanA());
    HashJoin mark =
        new HashJoin(
            List.of(b.internalId()),
            List.of(),
            JoinType.MARK,
            existsAB(),
            SipInfo.NONE,
            probe,
            build,
            List.of(),
            null);
    Schema schema = mark.schema();
    int keyGroup = probe.schema().groupPos(b.internalId());
    assertEquals(keyGroup, schema.groupPos(existsAB()));
    assertEquals(probe.schema().groups().size(), schema.groups().size());
    assertEquals(
        probe.schema().expressionsInScope().size() + 1, schema.expressionsInScope().size());
    assertEquals(LogicalType.BOOL, existsAB().type());
  }

  @Test
  void twoMarkKeysNeedFlatProbeKeys() {
    LogicalOperator probe = extended(scanA());
    LogicalOperator build = extended(scanA());
    HashJoin unflattened =
        new HashJoin(
            List.of(a.internalId(), b.internalId()),
            List.of(),
            JoinType.MARK,
            existsAB(),
            SipInfo.NONE,
            probe,
            build,
            List.of(),
            null);
    assertTrue(unflattened.requireFlatProbeKeys());
    LogicalOperator factorized = FlattenRules.flattenChildren(unflattened);
    HashJoin flattened = (HashJoin) factorized;
    Schema probeSchema = flattened.probe().schema();
    assertTrue(probeSchema.group(probeSchema.groupPos(a.internalId())).flat());
    assertTrue(probeSchema.group(probeSchema.groupPos(b.internalId())).flat());
    assertDoesNotThrow(() -> validate(factorized, Checkpoint.FACTORIZED));
    assertThrows(
        PlannerInvariantException.class, () -> validate(unflattened, Checkpoint.FACTORIZED));
  }

  @Test
  void markExpressionOnlyOnAMarkJoin() {
    LogicalOperator nbrScan = new ScanNodeTable(b, List.of(1L), List.of(), List.of());
    PlannerInvariantException withoutMark =
        assertThrows(
            PlannerInvariantException.class,
            () ->
                new HashJoin(
                    List.of(b.internalId()),
                    JoinType.MARK,
                    SipInfo.NONE,
                    extended(scanA()),
                    nbrScan,
                    List.of(),
                    null));
    assertTrue(withoutMark.getMessage().contains("MARK without a mark"), withoutMark.getMessage());
    for (JoinType type : List.of(JoinType.INNER, JoinType.LEFT, JoinType.COUNT)) {
      assertThrows(
          PlannerInvariantException.class,
          () ->
              new HashJoin(
                  List.of(b.internalId()),
                  List.of(),
                  type,
                  existsAB(),
                  SipInfo.NONE,
                  extended(scanA()),
                  nbrScan,
                  List.of(),
                  null),
          type.name());
    }
  }

  @Test
  void valueKeyedMarkJoinIsPrintableAndValid() {
    // A property-correlated subquery keys its join on the outer property; only mapping rejects it.
    PropertyExpression aId = prop(a, "ID");
    LogicalOperator probe = new ScanNodeTable(a, List.of(0L), List.of(aId), List.of());
    LogicalOperator build = new ScanNodeTable(b, List.of(1L), List.of(prop(b, "ID")), List.of());
    LogicalOperator mark =
        FlattenRules.flattenChildren(
            new HashJoin(
                List.of(),
                List.of(new JoinCondition(aId, prop(b, "ID"))),
                JoinType.MARK,
                existsAB(),
                SipInfo.NONE,
                probe,
                build,
                List.of(),
                null));
    String explain = new LogicalPlan(mark, NO_RESULT).explain();
    assertTrue(explain.startsWith("#0 HASH_JOIN[a.ID=b.ID]\n"), explain);
    for (Checkpoint checkpoint : Checkpoint.values()) {
      LogicalOperator validated =
          checkpoint == Checkpoint.FLATTEN_FREE ? Factorization.strip(mark) : mark;
      assertDoesNotThrow(() -> validate(validated, checkpoint), checkpoint.name());
    }
  }

  @Test
  void leftJoinIsPrintableAndValid() {
    LogicalOperator nbrScan = new ScanNodeTable(b, List.of(1L), List.of(), List.of());
    LogicalOperator left =
        FlattenRules.flattenChildren(
            new HashJoin(
                List.of(b.internalId()),
                JoinType.LEFT,
                SipInfo.NONE,
                extended(scanA()),
                nbrScan,
                List.of(),
                null));
    String explain = new LogicalPlan(left, NO_RESULT).explain();
    assertTrue(explain.startsWith("#0 HASH_JOIN[b._ID]\n"), explain);
    assertTrue(explain.contains("  join: LEFT\n"), explain);
    // FLATTEN_FREE rejects every flatten, so it validates the same join with its flattens
    // stripped; every other checkpoint validates the factorized join.
    LogicalOperator flattenFree = Factorization.strip(left);
    assertTrue(
        new LogicalPlan(flattenFree, NO_RESULT)
            .operators().stream().noneMatch(Flatten.class::isInstance));
    for (Checkpoint checkpoint : Checkpoint.values()) {
      LogicalOperator validated = checkpoint == Checkpoint.FLATTEN_FREE ? flattenFree : left;
      assertDoesNotThrow(() -> validate(validated, checkpoint), checkpoint.name());
    }
  }

  @Test
  void flatProbeKeys() {
    // A left join needs its probe key group flat: without the flatten every flatness checkpoint
    // rejects it.
    LogicalOperator nbrScan = new ScanNodeTable(b, List.of(1L), List.of(), List.of());
    HashJoin unflattened =
        new HashJoin(
            List.of(b.internalId()),
            JoinType.LEFT,
            SipInfo.NONE,
            extended(scanA()),
            nbrScan,
            List.of(),
            null);
    assertTrue(FlattenRules.flattenChildren(unflattened).children().getFirst() instanceof Flatten);
    assertThrows(
        PlannerInvariantException.class, () -> validate(unflattened, Checkpoint.FACTORIZED));
  }

  @Test
  void plannerOutputRejectsEstimates() {
    LogicalPlan plan = new LogicalPlan(scanA(), NO_RESULT);
    LogicalPlan estimated = plan.withEstimates(PlanEstimates.builder(plan).set(0, 1, 1).build());
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validateOperators(estimated, Checkpoint.PLANNER_OUTPUT));
    assertDoesNotThrow(() -> PlanValidator.validateOperators(estimated, Checkpoint.FACTORIZED));
  }

  // Top-k.

  @Test
  void topKOrderByPrintsNativelyAndReplacesTheLimit() {
    LogicalOperator scan = new ScanNodeTable(a, List.of(0L), List.of(prop(a, "name")), List.of());
    OrderBy topK =
        new OrderBy(
            List.of(prop(a, "name")),
            List.of(true),
            OptionalLong.empty(),
            OptionalLong.of(1),
            scan);
    assertEquals("a.name LIMIT 1", topK.printExpressions());
    OrderBy skipped =
        new OrderBy(
            List.of(prop(a, "name")), List.of(true), OptionalLong.of(2), OptionalLong.of(1), scan);
    assertEquals("a.name SKIP 2LIMIT 1", skipped.printExpressions());
    assertDoesNotThrow(() -> validate(topK, Checkpoint.FACTORIZED));
    assertRejected(topK, Checkpoint.PLANNER_OUTPUT, 0);
    LogicalOperator limited =
        new Limit(OptionalLong.empty(), OptionalLong.of(1), new MultiplicityReducer(topK));
    assertRejected(limited, Checkpoint.PHYSICAL_MAPPING, 0);
    OrderBy skipOnly =
        new OrderBy(
            List.of(prop(a, "name")),
            List.of(true),
            OptionalLong.of(2),
            OptionalLong.empty(),
            scan);
    for (Checkpoint checkpoint : Checkpoint.values()) {
      assertRejected(skipOnly, checkpoint, 0);
    }
  }

  // Chosen primary-key scans.

  private ScanNodeTable primaryKeyScan(
      NodeExpression node, List<Long> tables, PrimaryKeyScan key, List<PhysicalAlternative> alts) {
    return new ScanNodeTable(
        node,
        tables,
        List.of(prop(node, "name")),
        key.scanType(),
        Optional.of(key),
        List.of(),
        alts,
        null);
  }

  @Test
  void primaryKeyScanRulesHoldAtEveryRewriteCheckpoint() {
    PrimaryKeyScan key =
        new PrimaryKeyScan(prop(a, "ID"), int64("_6_1", 1), IndexAccessMode.REBUILT);
    ScanNodeTable valid = primaryKeyScan(a, List.of(0L), key, List.of());
    assertTrue(valid.schema().group(0).singleState());
    LogicalPlan plan = new LogicalPlan(valid, NO_RESULT);
    assertTrue(plan.explain().contains("  scan: PRIMARY_KEY_SCAN(_0_a.ID=1) mode=REBUILT\n"));
    assertEquals("IndexScan(a)", plan.encodeJoin());
    List<ScanNodeTable> invalid =
        List.of(
            primaryKeyScan(
                a,
                List.of(0L),
                new PrimaryKeyScan(prop(a, "name"), int64("_6_1", 1), IndexAccessMode.NATIVE),
                List.of()),
            primaryKeyScan(a, List.of(0L, 1L), key, List.of()),
            primaryKeyScan(
                a,
                List.of(0L),
                new PrimaryKeyScan(prop(a, "ID"), prop(a, "name"), IndexAccessMode.NATIVE),
                List.of()),
            primaryKeyScan(
                a,
                List.of(0L),
                key,
                List.of(new PrimaryKeyLookupCandidate(prop(a, "ID"), int64("_6_1", 1)))));
    for (Checkpoint checkpoint : Checkpoint.values()) {
      if (checkpoint != Checkpoint.PLANNER_OUTPUT) {
        assertDoesNotThrow(() -> validate(valid, checkpoint));
      }
      for (ScanNodeTable scan : invalid) {
        assertRejected(scan, checkpoint, 0);
      }
    }
    assertRejected(valid, Checkpoint.PLANNER_OUTPUT, 0);
    assertThrows(
        PlannerInvariantException.class,
        () ->
            new ScanNodeTable(
                a,
                List.of(0L),
                List.of(),
                ScanNodeTableType.SCAN,
                Optional.of(key),
                List.of(),
                List.of(),
                null));
  }

  /**
   * A secondary index scan of a non-primary-key property and a constant passes every checkpoint
   * that admits rewrite shapes; a primary-key property, a non-constant value, several tables, and a
   * scan type without its index scan are rejected.
   */
  @Test
  void secondaryIndexScanRulesHoldAtEveryRewriteCheckpoint() {
    PrimaryKeyScan key =
        PrimaryKeyScan.secondary(
            prop(a, "name"), int64("_6_1", 1), IndexAccessMode.NATIVE, "a_name_art");
    ScanNodeTable valid = primaryKeyScan(a, List.of(0L), key, List.of());
    assertFalse(valid.schema().group(0).singleState(), "every row with the key is scanned");
    LogicalPlan plan = new LogicalPlan(valid, NO_RESULT);
    assertTrue(
        plan.explain()
            .contains("  scan: SECONDARY_INDEX_SCAN(_0_a.name=1) index=a_name_art mode=NATIVE\n"),
        plan.explain());
    List<ScanNodeTable> invalid =
        List.of(
            primaryKeyScan(
                a,
                List.of(0L),
                PrimaryKeyScan.secondary(
                    prop(a, "ID"), int64("_6_1", 1), IndexAccessMode.NATIVE, "a_id_art"),
                List.of()),
            primaryKeyScan(a, List.of(0L, 1L), key, List.of()),
            primaryKeyScan(
                a,
                List.of(0L),
                PrimaryKeyScan.secondary(
                    prop(a, "name"), prop(a, "ID"), IndexAccessMode.NATIVE, "a_name_art"),
                List.of()));
    for (Checkpoint checkpoint : Checkpoint.values()) {
      if (checkpoint != Checkpoint.PLANNER_OUTPUT) {
        assertDoesNotThrow(() -> validate(valid, checkpoint));
      }
      for (ScanNodeTable scan : invalid) {
        assertRejected(scan, checkpoint, 0);
      }
    }
    assertThrows(
        PlannerInvariantException.class,
        () ->
            new ScanNodeTable(
                a,
                List.of(0L),
                List.of(),
                ScanNodeTableType.SECONDARY_INDEX_SCAN,
                Optional.empty(),
                List.of(),
                List.of(),
                null));
  }

  // Pushed predicates.

  private LogicalOperator pushed(BoundExpression conjunct, boolean filtered) {
    ScanNodeTable scan =
        new ScanNodeTable(
            a,
            List.of(0L),
            List.of(prop(a, "ID"), prop(a, "name")),
            ScanNodeTableType.SCAN,
            Optional.empty(),
            List.of(new PushedPredicate(prop(a, "ID"), conjunct)),
            List.of(),
            null);
    return filtered ? new Filter(conjunct, scan) : scan;
  }

  @Test
  void pushedPredicatesAreConvertibleHintsThatAFilterStillApplies() {
    BoundExpression reversed =
        comparison(ExpressionType.LESS_THAN, int64("_6_3", 3), prop(a, "ID"));
    LogicalOperator valid = pushed(reversed, true);
    assertDoesNotThrow(() -> validate(valid, Checkpoint.PHYSICAL_MAPPING));
    assertTrue(
        new LogicalPlan(valid, NO_RESULT)
            .explain()
            .contains("  predicates: _0_a.ID: LESS_THAN(3,a.ID)\n"));
    BoundExpression twoProperties = comparison(ExpressionType.EQUALS, prop(a, "ID"), prop(a, "ID"));
    BoundExpression otherProperty =
        comparison(ExpressionType.EQUALS, prop(a, "name"), int64("_6_3", 3));
    for (Checkpoint checkpoint : Checkpoint.values()) {
      assertRejected(pushed(reversed, false), checkpoint, 0);
      assertRejected(pushed(twoProperties, true), checkpoint, 1);
      assertRejected(pushed(otherProperty, true), checkpoint, 1);
    }
    assertRejected(valid, Checkpoint.PLANNER_OUTPUT, 1);
  }

  @Test
  void pushedNullTestIsConvertible() {
    LogicalOperator valid = pushed(TestExpressions.isNotNull(prop(a, "ID")), true);
    assertDoesNotThrow(() -> validate(valid, Checkpoint.PHYSICAL_MAPPING));
    BoundExpression otherProperty = TestExpressions.isNotNull(prop(a, "name"));
    for (Checkpoint checkpoint : Checkpoint.values()) {
      assertRejected(pushed(otherProperty, true), checkpoint, 1);
    }
  }

  @Test
  void pushedPredicateMustBeOnAScannedProperty() {
    BoundExpression conjunct = comparison(ExpressionType.EQUALS, prop(a, "name"), int64("_6_3", 3));
    ScanNodeTable scan =
        new ScanNodeTable(
            a,
            List.of(0L),
            List.of(prop(a, "ID")),
            ScanNodeTableType.SCAN,
            Optional.empty(),
            List.of(new PushedPredicate(prop(a, "name"), conjunct)),
            List.of(),
            null);
    // No filter above could evaluate a.name, so the scan itself is the violation.
    for (Checkpoint checkpoint : REWRITE_CHECKPOINTS) {
      PlannerInvariantException e =
          assertThrows(PlannerInvariantException.class, () -> validate(scan, checkpoint));
      assertTrue(e.getMessage().contains("not a scanned property"), e.getMessage());
    }
  }

  /** {@code FILTER(filter)} over {@code EXTEND(b)} that scans {@code since} and pushes one. */
  private LogicalOperator pushedOnExtend(PushedPredicate predicate, BoundExpression filter) {
    PropertyExpression since = TestExpressions.property("_4_", "", "since", LogicalType.INT64, 10);
    LogicalOperator scan = new ScanNodeTable(a, List.of(0L), List.of(), List.of());
    Extend extend =
        new Extend(
            a,
            b,
            ab,
            ExtendDirection.FWD,
            true,
            List.of(since),
            List.of(predicate),
            new Flatten(0, scan),
            List.of(),
            null);
    return new Filter(filter, extend);
  }

  @Test
  void pushedPredicatesOnExtensionsFollowTheScanRules() {
    PropertyExpression since = TestExpressions.property("_4_", "", "since", LogicalType.INT64, 10);
    BoundExpression onSince = comparison(ExpressionType.GREATER_THAN, since, int64("_6_3", 3));
    LogicalOperator valid = pushedOnExtend(new PushedPredicate(since, onSince), onSince);
    assertDoesNotThrow(() -> validate(valid, Checkpoint.PHYSICAL_MAPPING));
    assertTrue(
        new LogicalPlan(valid, NO_RESULT).explain().contains("  predicates: _4_.since: "),
        new LogicalPlan(valid, NO_RESULT).explain());
    assertRejected(valid, Checkpoint.PLANNER_OUTPUT, 1);
    BoundExpression onB = comparison(ExpressionType.EQUALS, prop(b, "ID"), int64("_6_4", 4));
    for (Checkpoint checkpoint : Checkpoint.values()) {
      // Not applied by any filter.
      assertRejected(
          pushedOnExtend(new PushedPredicate(since, onSince), TestExpressions.isNotNull(since)),
          checkpoint,
          1);
      // The neighbour's property is not one the extension scans.
      PushedPredicate neighbour = new PushedPredicate(prop(b, "ID"), onB);
      if (checkpoint != Checkpoint.PLANNER_OUTPUT) {
        PlannerInvariantException e =
            assertThrows(
                PlannerInvariantException.class,
                () -> validate(pushedOnExtend(neighbour, onSince), checkpoint));
        assertTrue(e.getMessage().contains("not a scanned property"), e.getMessage());
      }
    }
  }

  @Test
  void neighbourPropertyJoinIsOneBinding() {
    LogicalOperator nbrScan = new ScanNodeTable(b, List.of(1L), List.of(prop(b, "ID")), List.of());
    LogicalOperator joined =
        PlanBuilder.hashJoin(extended(scanA()), nbrScan, List.of(b.internalId()), List.of());
    assertDoesNotThrow(() -> PlanValidator.validateGraphPlan(joined, graph, List.of(predicate)));
  }

  @Test
  void nodeRebindingWithoutAJoinIsRejected() {
    // The projection drops b from scope, so the schema alone cannot see the second binding.
    LogicalOperator narrowed = new Projection(List.of(prop(a, "ID")), extended(scanA()));
    LogicalOperator rebound =
        new CrossProduct(narrowed, new ScanNodeTable(b, List.of(1L), List.of(), List.of()));
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validateGraphPlan(rebound, graph, List.of(predicate)));
  }

  @Test
  void joinBuildMustBindItsKeyNode() {
    LogicalOperator build = new ScanNodeTable(b, List.of(1L), List.of(), List.of());
    assertThrows(
        PlannerInvariantException.class,
        () ->
            PlanValidator.validateGraphPlan(
                new HashJoin(List.of(a.internalId()), extended(scanA()), build, List.of()),
                graph,
                List.of(predicate)));
  }

  @Test
  void finalProjectionMustListTheResultColumnsInOrder() {
    BoundExpression aId = prop(a, "ID");
    BoundExpression bId = prop(b, "ID");
    LogicalOperator nbrScan = new ScanNodeTable(b, List.of(1L), List.of(prop(b, "ID")), List.of());
    LogicalOperator input =
        PlanBuilder.hashJoin(extended(scanA()), nbrScan, List.of(b.internalId()), List.of());
    LogicalOperator projection = new Projection(List.of(aId, bId), input);
    BoundStatementResult inOrder = new BoundStatementResult(List.of(column(aId), column(bId)));
    BoundStatementResult swapped = new BoundStatementResult(List.of(column(bId), column(aId)));
    BoundStatementResult missing = new BoundStatementResult(List.of(column(aId)));
    assertDoesNotThrow(() -> PlanValidator.requireResultColumns(projection, inOrder));
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.requireResultColumns(projection, swapped));
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.requireResultColumns(projection, missing));
  }

  private static BoundStatementResult.Column column(BoundExpression expression) {
    return new BoundStatementResult.Column(
        expression.render(), LogicalType.INT64, true, expression);
  }
}
