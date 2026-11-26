package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.planner.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.SipInfo;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Mapping refusals over the native benchmark fixture database (stage 19, change 43): a deferred
 * operator, a hash join on a key that is not a node internal ID, a semi masker without a target in
 * its opposite subtree or mapped before its target, and an unavailable planned index access mode
 * fail at mapping with their diagnostics, before any governor reservation, buffer, or read snapshot
 * of the file. The mapping that succeeds is in {@link PhysicalMappingTest}.
 */
class PhysicalMappingSideEffectsTest {

  private static PipelineFixture fixture;

  @BeforeAll
  static void open() {
    fixture = NativeFixtures.benchmarkPipeline();
  }

  @AfterAll
  static void close() {
    fixture.close();
  }

  private static LogicalOperator find(LogicalOperator operator, Predicate<LogicalOperator> test) {
    return PhysicalMappingTest.find(operator, test);
  }

  /** The neighbour-property join of {@code NEIGHBOUR}, whose build root masks the probe scan. */
  private static LogicalOperator.HashJoin maskedNeighbourJoin() {
    LogicalOperator.HashJoin join =
        (LogicalOperator.HashJoin)
            find(
                fixture.optimize(HashJoinPipelineTest.NEIGHBOUR).root(),
                operator -> operator instanceof LogicalOperator.HashJoin);
    assertNotNull(join);
    assertInstanceOf(LogicalOperator.SemiMasker.class, join.build());
    assertEquals(SipInfo.BUILD_TO_PROBE, join.sipInfo());
    return join;
  }

  private UnsupportedFeatureException assertRejectedWithoutSideEffects(
      LogicalOperator root, String diagnostic) {
    long reserved = fixture.governor.outstandingBytes();
    long owners = fixture.governor.metrics().snapshot().ownersOutstanding();
    long snapshots = fixture.file.snapshotChecks();
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> fixture.mapFragment(root));
    assertEquals(diagnostic, failure.diagnosticId());
    assertEquals(reserved, fixture.governor.outstandingBytes(), "no governor reservation");
    assertEquals(owners, fixture.governor.metrics().snapshot().ownersOutstanding(), "no buffer");
    assertEquals(snapshots, fixture.file.snapshotChecks(), "no snapshot acquired");
    return failure;
  }

  private LogicalOperator subtree(int query, LogicalOperatorType type) {
    LogicalOperator found =
        find(
            fixture.optimize(PipelineFixture.benchmarkQuery(query)).root(),
            operator -> operator.type() == type);
    assertNotNull(found, "q" + query + " contains " + type);
    return found;
  }

  @Test
  void deferredOperatorsFailAtMappingBeforeAnySideEffect() {
    // A subquery correlated through a property keys its mark or count join on that property;
    // mapping names the key, not the join type.
    for (String query :
        List.of(
            "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID = a.ID }"
                + " RETURN a.ID",
            "MATCH (a:Person) RETURN COUNT { MATCH (a)-[:knows]->(b:Person) WHERE b.ID = a.ID }")) {
      LogicalOperator root = fixture.optimize(query).root();
      LogicalOperator.HashJoin keyed =
          (LogicalOperator.HashJoin)
              find(
                  root,
                  operator ->
                      operator instanceof LogicalOperator.HashJoin j
                          && !j.valueConditions().isEmpty());
      assertNotNull(keyed, query);
      assertEquals(
          query.contains("EXISTS") ? JoinType.MARK : JoinType.COUNT, keyed.joinType(), query);
      UnsupportedFeatureException failure =
          assertRejectedWithoutSideEffects(root, "LBJ-processor-hash-join");
      assertTrue(
          failure.getMessage().contains("a.ID is not a node internal ID"), failure.getMessage());
      assertFalse(failure.getMessage().contains(keyed.joinType().name()), failure.getMessage());
    }
    // A masker mapped without its join cannot resolve its targets.
    UnsupportedFeatureException masker =
        assertRejectedWithoutSideEffects(
            subtree(1, LogicalOperatorType.SEMI_MASKER), "LBJ-processor-semi-masker");
    assertTrue(masker.getMessage().contains("SEMI_MASKER on"), masker.getMessage());
    LogicalOperator intersection =
        find(
            fixture.optimizeWithIntersection(PipelineFixture.benchmarkQuery(30)).root(),
            operator -> operator.type() == LogicalOperatorType.INTERSECT);
    assertNotNull(intersection);
    assertRejectedWithoutSideEffects(intersection, "LBJ-processor-intersect");
    // "Aggregate plan rejected": an ordered aggregate above an intersect fails with the intersect's
    // diagnostic, never an aggregate, distinct, or order-by one.
    LogicalOperator orderedAggregate =
        fixture
            .optimizeWithIntersection(
                "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), (a)-[:knows]->(c)"
                    + " RETURN a.ID, COUNT(*) AS n ORDER BY n DESC LIMIT 3")
            .root();
    assertNotNull(
        find(orderedAggregate, operator -> operator.type() == LogicalOperatorType.ORDER_BY));
    assertNotNull(
        find(orderedAggregate, operator -> operator.type() == LogicalOperatorType.AGGREGATE));
    assertRejectedWithoutSideEffects(orderedAggregate, "LBJ-processor-intersect");
    LogicalOperator scan = subtree(1, LogicalOperatorType.SCAN_NODE_TABLE);
    // Change 116: an unmarked optional accumulate maps like a regular one; a marked accumulate is
    // not representable in the logical plan.
    assertDoesNotThrow(
        () -> fixture.mapFragment(new LogicalOperator.Accumulate(AccumulateType.OPTIONAL_, scan)));
    LogicalOperator other =
        find(
            fixture.optimize(PipelineFixture.benchmarkQuery(1)).root(),
            operator ->
                operator instanceof LogicalOperator.ScanNodeTable candidate
                    && !candidate
                        .node()
                        .uniqueName()
                        .equals(((LogicalOperator.ScanNodeTable) scan).node().uniqueName()));
    assertNotNull(other);
    assertRejectedWithoutSideEffects(
        new LogicalOperator.CrossProduct(scan, other), "LBJ-processor-cross-product");
    LogicalPlan count = fixture.optimize("MATCH (a:Person)-[:knows]->(b:Person) RETURN count(*)");
    LogicalOperator countRel =
        find(count.root(), operator -> operator.type() == LogicalOperatorType.COUNT_REL_TABLE);
    if (countRel != null) {
      assertRejectedWithoutSideEffects(countRel, "LBJ-processor-count-rel-table");
    } else {
      assertNotNull(fixture.mapFragment(count.root()));
    }
  }

  @Test
  void aHashJoinKeyThatIsNotANodeInternalIdIsRejectedNamingTheKey() {
    LogicalOperator.HashJoin join = maskedNeighbourJoin();
    BoundExpression.PropertyExpression key = join.joinNodeIds().getFirst();
    // The logical join admits only `_ID` properties; one typed as a value still must not map.
    BoundExpression.PropertyExpression valueKey =
        new BoundExpression.PropertyExpression(
            key.propertyName(),
            key.variableUniqueName(),
            key.rawVariableName(),
            LogicalType.INT64,
            key.infos(),
            key.alias(),
            key.span());
    LogicalOperator.HashJoin keyed =
        new LogicalOperator.HashJoin(
            List.of(valueKey),
            JoinType.INNER,
            SipInfo.NONE,
            join.probe(),
            ((LogicalOperator.SemiMasker) join.build()).child(),
            join.alternatives(),
            null);
    UnsupportedFeatureException failure =
        assertRejectedWithoutSideEffects(keyed, "LBJ-processor-hash-join");
    assertTrue(
        failure.getMessage().contains("HASH_JOIN key " + valueKey.render()), failure.getMessage());
    assertTrue(failure.getMessage().contains("not a node internal ID"), failure.getMessage());
    BoundExpression.PropertyExpression property =
        new BoundExpression.PropertyExpression(
            "name",
            key.variableUniqueName(),
            key.rawVariableName(),
            LogicalType.STRING,
            key.infos(),
            null,
            key.span());
    assertThrows(
        PlannerInvariantException.class,
        () ->
            new LogicalOperator.HashJoin(
                List.of(property), join.probe(), join.build(), join.alternatives()),
        "a property-keyed join cannot reach the mapper");
  }

  @Test
  void aSemiMaskerWithoutATargetInTheOppositeSubtreeIsRejectedNamingIt() {
    LogicalOperator.HashJoin join = maskedNeighbourJoin();
    LogicalOperator.SemiMasker masker = (LogicalOperator.SemiMasker) join.build();
    LogicalOperator.SemiMasker orphan =
        new LogicalOperator.SemiMasker(
            masker.keyType(),
            masker.key(),
            masker.nodeTableIds(),
            List.of("no_such_rel"),
            masker.child());
    LogicalOperator.HashJoin orphaned =
        new LogicalOperator.HashJoin(
            join.joinNodeIds(),
            join.joinType(),
            join.sipInfo(),
            join.probe(),
            orphan,
            join.alternatives(),
            null);
    UnsupportedFeatureException failure =
        assertRejectedWithoutSideEffects(orphaned, "LBJ-processor-semi-masker");
    assertTrue(
        failure.getMessage().contains("SEMI_MASKER on " + masker.key().render()),
        failure.getMessage());
    assertTrue(failure.getMessage().contains("no EXTEND_NBR_NODE target"), failure.getMessage());
  }

  @Test
  void aTargetMappedAfterItsMaskerIsRejectedNamingTheMaskerAndTarget() {
    LogicalOperator.HashJoin join = maskedNeighbourJoin();
    LogicalOperator.SemiMasker masker = (LogicalOperator.SemiMasker) join.build();
    // Maskers on the build root, but the probe (holding the target) is mapped after the build.
    SipInfo inconsistent =
        new SipInfo(
            SemiMaskPosition.ON_BUILD,
            SipDependency.PROBE_DEPENDS_ON_BUILD,
            SipDirection.BUILD_TO_PROBE);
    LogicalOperator.HashJoin late =
        new LogicalOperator.HashJoin(
            join.joinNodeIds(),
            join.joinType(),
            inconsistent,
            join.probe(),
            masker,
            join.alternatives(),
            null);
    UnsupportedFeatureException failure =
        assertRejectedWithoutSideEffects(late, "LBJ-processor-semi-masker");
    assertTrue(
        failure.getMessage().contains("SEMI_MASKER on " + masker.key().render()),
        failure.getMessage());
    assertTrue(
        failure.getMessage().contains("SCAN_NODE_TABLE")
            && failure.getMessage().contains("is not mapped before its masker"),
        failure.getMessage());
  }

  @Test
  void anUnavailablePlannedAccessModeNamesTableIndexAndMode() {
    LogicalOperator.ScanNodeTable primaryKey =
        (LogicalOperator.ScanNodeTable)
            find(
                fixture.optimize("MATCH (p:Person) WHERE p.ID = 1000042 RETURN p.firstName").root(),
                operator ->
                    operator instanceof LogicalOperator.ScanNodeTable scan
                        && scan.scanType() == ScanNodeTableType.PRIMARY_KEY_SCAN);
    assertNotNull(primaryKey);
    PrimaryKeyScan planned = primaryKey.primaryKeyScan().orElseThrow();
    IndexAccessMode other =
        planned.mode() == IndexAccessMode.NATIVE ? IndexAccessMode.REBUILT : IndexAccessMode.NATIVE;
    LogicalOperator changed =
        new LogicalOperator.ScanNodeTable(
            primaryKey.node(),
            primaryKey.tableIds(),
            primaryKey.properties(),
            ScanNodeTableType.PRIMARY_KEY_SCAN,
            Optional.of(new PrimaryKeyScan(planned.key(), planned.value(), other)),
            primaryKey.pushedPredicates(),
            primaryKey.alternatives(),
            null);
    long snapshots = fixture.file.snapshotChecks();
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> fixture.mapFragment(changed));
    assertEquals("LBJ-processor-primary-key-scan-node-table", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("Person"), failure.getMessage());
    assertTrue(failure.getMessage().contains("_PK"), failure.getMessage());
    assertTrue(failure.getMessage().contains(other.name()), failure.getMessage());
    assertEquals(snapshots, fixture.file.snapshotChecks());
  }
}
