package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.scan.StorageView;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.spi.IndexProbeContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeOffsetMask;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ProviderMemory;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Mapping refusals over the native benchmark fixture database: a deferred operator, a hash join on
 * a key that is not a node internal ID, a semi masker without a target in its opposite subtree or
 * mapped before its target, and an unavailable planned index access mode fail at mapping with their
 * diagnostics, before any governor reservation, buffer, or read snapshot of the file. The mapping
 * that succeeds is in {@link PhysicalMappingTest}.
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
    // A subquery correlated through a property keys its mark or count join on that property, and
    // maps; a nested value key does not.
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
      assertNotNull(fixture.mapFragment(root), query);
      // A value key whose build side has another type, or a nested type, does not map.
      JoinCondition condition = keyed.valueConditions().getFirst();
      BoundExpression.PropertyExpression buildKey =
          (BoundExpression.PropertyExpression) condition.buildKey();
      // A correlated INTERVAL key (the same expression on both sides) does not map either.
      for (LogicalType retyped :
          List.of(
              LogicalType.STRING,
              LogicalType.list(LogicalType.INT64),
              LogicalType.of(LogicalTypeId.INTERVAL))) {
        BoundExpression.PropertyExpression other =
            new BoundExpression.PropertyExpression(
                buildKey.propertyName(),
                buildKey.variableUniqueName(),
                buildKey.rawVariableName(),
                retyped,
                buildKey.infos(),
                buildKey.alias(),
                buildKey.span());
        BoundExpression probeKey =
            retyped.equals(LogicalType.STRING) ? condition.probeKey() : other;
        boolean interval = retyped.id() == LogicalTypeId.INTERVAL;
        LogicalOperator.HashJoin mismatched =
            new LogicalOperator.HashJoin(
                keyed.joinNodeIds(),
                List.of(new JoinCondition(probeKey, other)),
                keyed.joinType(),
                keyed.mark(),
                keyed.sipInfo(),
                keyed.probe(),
                keyed.build(),
                keyed.alternatives(),
                null);
        UnsupportedFeatureException failure =
            assertRejectedWithoutSideEffects(mismatched, "LBJ-processor-hash-join");
        assertTrue(
            failure.getMessage().contains(interval ? "correlated INTERVAL key" : "HASH_JOIN key"),
            failure.getMessage());
      }
    }
    // A masker mapped without its join cannot resolve its targets.
    UnsupportedFeatureException masker =
        assertRejectedWithoutSideEffects(
            subtree(1, LogicalOperatorType.SEMI_MASKER), "LBJ-processor-semi-masker");
    assertTrue(masker.getMessage().contains("SEMI_MASKER on"), masker.getMessage());
    LogicalOperator scan = subtree(1, LogicalOperatorType.SCAN_NODE_TABLE);
    // An unmarked optional accumulate maps like a regular one; a marked accumulate is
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
    // A cross product maps.
    assertNotNull(fixture.mapFragment(new LogicalOperator.CrossProduct(scan, other)));
    // A direct relationship-table count maps.
    LogicalPlan count = fixture.optimize("MATCH (a:Person)-[:knows]->(b:Person) RETURN count(*)");
    assertNotNull(
        find(count.root(), operator -> operator.type() == LogicalOperatorType.COUNT_REL_TABLE));
    assertNotNull(fixture.mapFragment(count.root()));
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
        keepUniqueness(
            join,
            new LogicalOperator.HashJoin(
                join.joinNodeIds(),
                join.joinType(),
                join.sipInfo(),
                join.probe(),
                orphan,
                join.alternatives(),
                null));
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
        keepUniqueness(
            join,
            new LogicalOperator.HashJoin(
                join.joinNodeIds(),
                join.joinType(),
                inconsistent,
                join.probe(),
                masker,
                join.alternatives(),
                null));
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

  /**
   * A primary-key scan planned on an index whose rebuild was denied after planning still maps,
   * because its lookups degrade to scanning the key column; any other mode still fails.
   */
  @Test
  void aPlanOnAnIndexWhoseRebuildWasDeniedAfterPlanningStillMaps() {
    LogicalOperator.ScanNodeTable primaryKey =
        (LogicalOperator.ScanNodeTable)
            find(
                fixture.optimize("MATCH (p:Person) WHERE p.ID = 1000042 RETURN p.firstName").root(),
                operator ->
                    operator instanceof LogicalOperator.ScanNodeTable scan
                        && scan.scanType() == ScanNodeTableType.PRIMARY_KEY_SCAN);
    assertNotNull(primaryKey);
    long tableId = primaryKey.tableIds().getFirst();
    NodeTableSource person = fixture.storage.nodeTables().get(tableId);
    IndexDescriptor planned = person.indexDescriptor("_PK");
    IndexDescriptor denied = planned.withDeniedRebuild("rebuild denied; retry after 1000 ms");
    assertEquals(
        planned.plannedMode().name(), primaryKey.primaryKeyScan().orElseThrow().mode().name());
    Map<Long, NodeTableSource> nodes = new HashMap<>(fixture.storage.nodeTables());
    nodes.put(tableId, new DeniedIndexSource(person, denied));
    StorageView view =
        new StorageView(
            fixture.storage.catalog(),
            nodes,
            fixture.storage.relTables(),
            fixture.storage.temporalAdjacency());
    List<BoundExpression> outputs = primaryKey.schema().expressionsInScope();
    List<String> names = new ArrayList<>();
    for (BoundExpression output : outputs) {
      names.add(output.uniqueName());
    }
    assertDoesNotThrow(() -> PhysicalMapper.map(primaryKey, names, outputs, view));

    PrimaryKeyScan scan = primaryKey.primaryKeyScan().orElseThrow();
    IndexAccessMode other =
        scan.mode() == IndexAccessMode.NATIVE ? IndexAccessMode.REBUILT : IndexAccessMode.NATIVE;
    LogicalOperator changed =
        new LogicalOperator.ScanNodeTable(
            primaryKey.node(),
            primaryKey.tableIds(),
            primaryKey.properties(),
            ScanNodeTableType.PRIMARY_KEY_SCAN,
            Optional.of(new PrimaryKeyScan(scan.key(), scan.value(), other)),
            primaryKey.pushedPredicates(),
            primaryKey.alternatives(),
            null);
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> PhysicalMapper.map(changed, names, outputs, view));
    assertEquals("LBJ-processor-primary-key-scan-node-table", failure.diagnosticId());
  }

  /** A node table whose named descriptor is a denied rebuild; every other call delegates. */
  private record DeniedIndexSource(NodeTableSource table, IndexDescriptor denied)
      implements NodeTableSource {

    @Override
    public String tableName() {
      return table.tableName();
    }

    @Override
    public long tableId() {
      return table.tableId();
    }

    @Override
    public int columnCount() {
      return table.columnCount();
    }

    @Override
    public String columnName(int columnId) {
      return table.columnName(columnId);
    }

    @Override
    public LogicalTypeFrame columnType(int columnId) {
      return table.columnType(columnId);
    }

    @Override
    public List<VectorLayout> scanVectorLayouts(int[] columnIds) {
      return table.scanVectorLayouts(columnIds);
    }

    @Override
    public long cardinality() {
      return table.cardinality();
    }

    @Override
    public int numNodeGroups() {
      return table.numNodeGroups();
    }

    @Override
    public long numRowsInNodeGroup(int groupIndex) {
      return table.numRowsInNodeGroup(groupIndex);
    }

    @Override
    public boolean isVisible(long offset) {
      return table.isVisible(offset);
    }

    @Override
    public int primaryKeyColumnId() {
      return table.primaryKeyColumnId();
    }

    @Override
    public IndexDescriptor indexDescriptor(String name) {
      return name.equals(denied.info().name()) ? denied : table.indexDescriptor(name);
    }

    @Override
    public IndexProbeContext newIndexReadContext(ProviderMemory memory) {
      return table.newIndexReadContext(memory);
    }

    @Override
    public long lookupPrimaryKey(ValueVector keys, int position, IndexProbeContext context) {
      return table.lookupPrimaryKey(keys, position, context);
    }

    @Override
    public NodeTableScan scan(
        ReadSnapshot snapshot,
        List<Integer> columnIds,
        Map<Integer, ColumnPredicateSet> predicates,
        NodeOffsetMask semiMask,
        ScanRowFilter rowFilter,
        ProviderMemory memory) {
      return table.scan(snapshot, columnIds, predicates, semiMask, rowFilter, memory);
    }
  }

  /** {@code rebuilt} with {@code join}'s build-key uniqueness by multiplicity. */
  private static LogicalOperator.HashJoin keepUniqueness(
      LogicalOperator.HashJoin join, LogicalOperator.HashJoin rebuilt) {
    return join.uniqueByMultiplicity() ? rebuilt.withUniqueByMultiplicity() : rebuilt;
  }
}
