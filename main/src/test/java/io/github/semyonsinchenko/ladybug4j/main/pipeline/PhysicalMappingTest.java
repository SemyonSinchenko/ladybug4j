package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.planner.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.FactorizationGroup;
import io.github.semyonsinchenko.ladybug4j.planner.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.Schema;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.SipInfo;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSetDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The physical mapper over real optimized plans (stage 19 tasks 1.2, 3.2, and 3.3, stage 20 task
 * 1.3): the benchmark operator variants against the design D3 table, including the hash-join key
 * count, probe-key flatness, build uniqueness, and SIP direction, and the semi-masker key and
 * target types, deterministic IDs and explanations, the root result collector, descriptors equal to
 * the logical schema groups, deferred operators failing at mapping without side effects, the
 * unavailable access-mode diagnostic, distinct boundary kinds, the accumulate dependency pipeline,
 * and the aggregate pipeline cut (change 43).
 */
class PhysicalMappingTest {

  static final Path VARIANTS =
      Path.of("src/test/resources/golden/pipeline/benchmark-operator-variants.txt");

  /** Design D3: each logical variant, mapped as implemented or with its placeholder diagnostic. */
  static final Map<String, String> D3_TABLE =
      Map.ofEntries(
          Map.entry("SCAN_NODE_TABLE(SCAN)", "implemented"),
          Map.entry("SCAN_NODE_TABLE(PRIMARY_KEY_SCAN)", "implemented"),
          Map.entry("SCAN_NODE_TABLE(SECONDARY_INDEX_SCAN)", "implemented"),
          Map.entry("EXTEND(FWD)", "implemented"),
          Map.entry("EXTEND(BWD)", "implemented"),
          Map.entry("EXTEND(BOTH)", "implemented"),
          Map.entry("NODE_LABEL_FILTER", "implemented"),
          Map.entry("FILTER", "implemented"),
          Map.entry("PROJECTION", "implemented"),
          Map.entry("FLATTEN", "implemented"),
          Map.entry("LIMIT", "implemented"),
          Map.entry("MULTIPLICITY_REDUCER", "implemented"),
          Map.entry("DUMMY_SCAN", "implemented"),
          Map.entry("EMPTY_RESULT", "implemented"),
          Map.entry("ACCUMULATE(REGULAR, flat)", "implemented"),
          Map.entry("ACCUMULATE(REGULAR, unflat)", "implemented"),
          Map.entry("ACCUMULATE(OPTIONAL_, flat)", "implemented"),
          Map.entry("ACCUMULATE(OPTIONAL_, unflat)", "implemented"),
          Map.entry(
              "HASH_JOIN(INNER, keys=1, probeKey=unflat, build=unique, sip=BUILD_TO_PROBE)",
              "implemented"),
          Map.entry(
              "HASH_JOIN(INNER, keys=1, probeKey=unflat, build=unique, sip=NONE)", "implemented"),
          Map.entry(
              "HASH_JOIN(INNER, keys=1, probeKey=flat, build=non-unique, sip=BUILD_TO_PROBE)",
              "implemented"),
          Map.entry(
              "HASH_JOIN(INNER, keys=1, probeKey=flat, build=non-unique, sip=NONE)", "implemented"),
          Map.entry(
              "HASH_JOIN(INNER, keys=1, probeKey=flat, build=non-unique, sip=PROBE_TO_BUILD)",
              "implemented"),
          Map.entry(
              "HASH_JOIN(INNER, keys=2, probeKey=flat, build=non-unique, sip=BUILD_TO_PROBE)",
              "implemented"),
          Map.entry(
              "HASH_JOIN(INNER, keys=2, probeKey=flat, build=non-unique, sip=NONE)", "implemented"),
          Map.entry("QUERY_PRIMARY_KEY_LOOKUP", "implemented"),
          Map.entry("HASH_JOIN(LEFT)", "implemented"),
          Map.entry("HASH_JOIN(MARK)", "implemented"),
          Map.entry("HASH_JOIN(COUNT)", "implemented"),
          Map.entry("SEMI_MASKER(NODE, SCAN_NODE, tables=1)", "implemented"),
          Map.entry("SEMI_MASKER(NODE, EXTEND_NBR_NODE, tables=1)", "implemented"),
          Map.entry("INTERSECT", "LBJ-processor-intersect"),
          Map.entry("CROSS_PRODUCT", "LBJ-processor-cross-product"),
          Map.entry("AGGREGATE", "implemented"),
          Map.entry("DISTINCT", "implemented"),
          Map.entry("ORDER_BY", "implemented"),
          Map.entry("ORDER_BY(TOP_K)", "implemented"),
          Map.entry("COUNT_REL_TABLE", "LBJ-processor-count-rel-table"));

  private static PipelineFixture fixture;

  @BeforeAll
  static void open() {
    fixture = PipelineFixture.benchmark();
  }

  @AfterAll
  static void close() {
    fixture.close();
  }

  static String variant(LogicalOperator operator) {
    return switch (operator) {
      case LogicalOperator.ScanNodeTable scan -> "SCAN_NODE_TABLE(" + scan.scanType() + ")";
      case LogicalOperator.Extend extend -> "EXTEND(" + extend.direction() + ")";
      case LogicalOperator.HashJoin join -> hashJoinVariant(join);
      case LogicalOperator.SemiMasker masker ->
          "SEMI_MASKER("
              + masker.keyType()
              + ", "
              + masker.targetType()
              + ", tables="
              + masker.nodeTableIds().size()
              + ")";
      case LogicalOperator.OrderBy orderBy -> orderBy.topK() ? "ORDER_BY(TOP_K)" : "ORDER_BY";
      case LogicalOperator.Accumulate accumulate -> {
        boolean unflat = false;
        for (BoundExpression payload : accumulate.child().schema().expressionsInScope()) {
          FactorizationGroup group =
              accumulate.child().schema().group(accumulate.child().schema().groupPos(payload));
          unflat |= !group.flat() && !group.singleState();
        }
        yield "ACCUMULATE(" + accumulate.accumulateType() + (unflat ? ", unflat)" : ", flat)");
      }
      default -> operator.type().name();
    };
  }

  /**
   * The native flatten-rule inputs of a hash join: key count, whether the probe key stays unflat,
   * whether native {@code JoinNodeIDUniquenessAnalyzer} proves the build keys unique, and the SIP
   * direction.
   */
  static String hashJoinVariant(LogicalOperator.HashJoin join) {
    if (join.joinType() != io.github.semyonsinchenko.ladybug4j.planner.JoinType.INNER) {
      return "HASH_JOIN(" + join.joinType() + ")";
    }
    BoundExpression key = join.joinNodeIds().getFirst();
    Schema probe = join.probe().schema();
    FactorizationGroup group = probe.group(probe.groupPos(key));
    boolean flat = join.joinNodeIds().size() > 1 || group.flat() || group.singleState();
    return "HASH_JOIN(INNER, keys="
        + join.joinNodeIds().size()
        + ", probeKey="
        + (flat ? "flat" : "unflat")
        + ", build="
        + (join.joinNodeIds().size() == 1 && unique(join.build(), key) ? "unique" : "non-unique")
        + ", sip="
        + join.sipInfo().direction()
        + ")";
  }

  private static boolean unique(LogicalOperator operator, BoundExpression key) {
    return switch (operator) {
      case LogicalOperator.Filter filter -> unique(filter.child(), key);
      case LogicalOperator.Flatten flatten -> unique(flatten.child(), key);
      case LogicalOperator.Limit limit -> unique(limit.child(), key);
      case LogicalOperator.Projection projection -> unique(projection.child(), key);
      case LogicalOperator.SemiMasker masker -> unique(masker.child(), key);
      case LogicalOperator.ScanNodeTable scan ->
          scan.node().internalId().uniqueName().equals(key.uniqueName());
      default -> false;
    };
  }

  private static void variants(
      int query, LogicalOperator operator, Map<String, TreeSet<Integer>> seen) {
    seen.computeIfAbsent(variant(operator), ignored -> new TreeSet<>()).add(query);
    for (LogicalOperator child : operator.children()) {
      variants(query, child, seen);
    }
  }

  @Test
  void everyBenchmarkOperatorVariantIsInTheDesignMappingTable() throws IOException {
    Map<String, TreeSet<Integer>> seen = new TreeMap<>();
    for (int query = 1; query <= 30; query++) {
      variants(query, fixture.optimize(PipelineFixture.benchmarkQuery(query)).root(), seen);
    }
    StringBuilder listing = new StringBuilder();
    for (Map.Entry<String, TreeSet<Integer>> entry : seen.entrySet()) {
      String mapping = D3_TABLE.get(entry.getKey());
      assertNotNull(mapping, "variant " + entry.getKey() + " is missing from the design D3 table");
      listing
          .append(entry.getKey())
          .append(" -> ")
          .append(mapping)
          .append(" in ")
          .append(entry.getValue())
          .append('\n');
    }
    if (Boolean.getBoolean("ladybug4j.updateGoldens")) {
      Files.createDirectories(VARIANTS.getParent());
      Files.writeString(VARIANTS, listing.toString());
    }
    assertEquals(Files.readString(VARIANTS), listing.toString());
  }

  @Test
  void mappingIsDeterministicAndRootedAtAResultCollector() {
    String query =
        "MATCH (a:Person)-[s:studyAt]->(o:Organisation) WHERE a.firstName = 'First002' "
            + "RETURN a.ID, s.classYear";
    LogicalPlan logical = fixture.optimize(query);
    PhysicalPlan first =
        io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper.map(logical, fixture.storage);
    PhysicalPlan second =
        io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper.map(logical, fixture.storage);
    assertEquals(first.explain(), second.explain());
    assertEquals(first.operatorCount(), second.operatorCount());
    for (int id = 0; id < first.operatorCount(); id++) {
      assertEquals(first.operator(id).type(), second.operator(id).type());
      assertEquals(id, first.operator(id).id());
    }
    ResultCollector root = assertInstanceOf(ResultCollector.class, first.root());
    assertTrue(root.isRoot());
    assertEquals(first.operatorCount() - 1, root.id(), "children are numbered before parents");
    assertEquals(List.of("a.ID", "s.classYear"), first.columnNames());
  }

  @Test
  void descriptorsEqualTheLogicalSchemaGroups() {
    LogicalPlan logical =
        fixture.optimize(
            "MATCH (a:Person)-[s:studyAt]->(o:Organisation) RETURN a.ID, a.firstName, s.classYear");
    PhysicalPlan plan =
        io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper.map(logical, fixture.storage);
    ResultSetDescriptor descriptor = plan.pipelines().getLast().descriptor();
    List<FactorizationGroup> groups = logical.root().schema().groups();
    assertEquals(groups.size(), descriptor.chunks().size());
    for (int g = 0; g < groups.size(); g++) {
      ResultSetDescriptor.ChunkDescriptor chunk = descriptor.chunks().get(g);
      assertEquals(groups.get(g).singleState(), chunk.singleState());
      assertEquals(groups.get(g).flat(), chunk.flat());
      List<String> names = new ArrayList<>();
      for (BoundExpression expression : groups.get(g).expressions()) {
        names.add(expression.uniqueName());
      }
      assertEquals(names, chunk.expressions());
      assertFalse(chunk.operatorOwned());
    }
  }

  /** The first operator in pre-order satisfying {@code test}. */
  static LogicalOperator find(LogicalOperator operator, Predicate<LogicalOperator> test) {
    if (test.test(operator)) {
      return operator;
    }
    for (LogicalOperator child : operator.children()) {
      LogicalOperator found = find(child, test);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private LogicalOperator subtree(int query, LogicalOperatorType type) {
    LogicalOperator found =
        find(
            fixture.optimize(PipelineFixture.benchmarkQuery(query)).root(),
            operator -> operator.type() == type);
    assertNotNull(found, "q" + query + " contains " + type);
    return found;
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

  /** The pipeline whose sink is {@code sink}. */
  private static Pipeline pipelineEndingAt(PhysicalPlan plan, PhysicalOperatorType sink) {
    for (Pipeline pipeline : plan.pipelines()) {
      if (pipeline.sink().type() == sink) {
        return pipeline;
      }
    }
    throw new AssertionError("no pipeline ends at " + sink + "\n" + plan.explain());
  }

  /** Change 43 "Grouped aggregate pipelines" and "Ungrouped aggregate pipelines". */
  @Test
  void anAggregateEndsAChildPipelineAndItsScanStartsTheDependentOne() {
    for (String[] query :
        new String[][] {
          {"MATCH (p:Person) RETURN p.gender, COUNT(*)", "HashAggregate", "HashAggregateScan"},
          {"MATCH (p:Person) RETURN COUNT(*)", "SimpleAggregate", "SimpleAggregateScan"}
        }) {
      PhysicalPlan plan = fixture.map(query[0]);
      Pipeline child = pipelineEndingAt(plan, PhysicalOperatorType.AGGREGATE);
      assertEquals(PhysicalOperatorType.SCAN_NODE_TABLE, child.source().type(), query[0]);
      assertTrue(child.sink().describe().startsWith(query[1] + " "), child.sink().describe());
      Pipeline root = plan.pipelines().getLast();
      assertEquals(PhysicalOperatorType.AGGREGATE_SCAN, root.source().type(), query[0]);
      assertTrue(root.source().describe().startsWith(query[2] + " "), root.source().describe());
      assertEquals(List.of(child), root.dependencies(), query[0]);
      assertEquals(child.sink().id() + 1, root.source().id(), "the scan takes the next ID");
      String explain = plan.explain();
      assertTrue(explain.contains("AGGREGATE " + query[1]), explain);
      assertTrue(explain.contains("AGGREGATE_SCAN " + query[2]), explain);
    }
  }

  /** Change 44 "Distinct pipelines": a hash aggregate without aggregates, then its scan. */
  @Test
  void aDistinctEndsAChildPipelineInAHashAggregateWithoutAggregates() {
    String query = "MATCH (p:Person) RETURN DISTINCT p.gender";
    PhysicalPlan plan = fixture.map(query);
    Pipeline child = pipelineEndingAt(plan, PhysicalOperatorType.AGGREGATE);
    assertEquals(PhysicalOperatorType.SCAN_NODE_TABLE, child.source().type());
    String sink = child.sink().describe();
    assertTrue(sink.startsWith("HashAggregate keys=[p.gender] at "), sink);
    assertTrue(sink.endsWith(" aggregates=[]"), sink);
    Pipeline root = plan.pipelines().getLast();
    assertEquals(PhysicalOperatorType.AGGREGATE_SCAN, root.source().type());
    assertTrue(root.source().describe().startsWith("HashAggregateScan "));
    assertEquals(List.of(child), root.dependencies());
    assertEquals(child.sink().id() + 1, root.source().id(), "the scan takes the next ID");
    assertEquals(2, plan.pipelines().size(), plan.explain());
  }

  private static List<PhysicalOperatorType> types(Pipeline pipeline) {
    List<PhysicalOperatorType> types = new ArrayList<>();
    for (PhysicalOperator operator : pipeline.operators()) {
      types.add(operator.type());
    }
    return types;
  }

  /** Change 45 "Full-sort pipelines" and native {@code OrderByPrintInfo}. */
  @Test
  void aFullSortEndsAChildPipelineAndItsScanStartsTheOneWorkerRoot() {
    PhysicalPlan plan =
        fixture.map("MATCH (p:Person) RETURN p.ID, p.firstName ORDER BY p.firstName");
    Pipeline child = pipelineEndingAt(plan, PhysicalOperatorType.ORDER_BY);
    assertEquals(PhysicalOperatorType.SCAN_NODE_TABLE, child.source().type());
    assertEquals("Order By: p.firstName, Expressions: p.ID,p.firstName", child.sink().describe());
    Pipeline root = plan.pipelines().getLast();
    assertEquals(PhysicalOperatorType.ORDER_BY_SCAN, root.source().type());
    assertEquals(List.of(child), root.dependencies());
    assertEquals(child.sink().id() + 1, root.source().id(), "the scan takes the next ID");
    assertEquals(
        1,
        root.source()
            .maxParallelism(
                io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions.withThreads(4)),
        plan.explain());
    assertEquals(2, plan.pipelines().size(), plan.explain());
  }

  /** Change 45 "Top-k explanation": native {@code TopKPrintInfo} above the aggregate scan. */
  @Test
  void aTopKShowsKeySkipAndLimitAboveTheAggregateScan() {
    PhysicalPlan plan =
        fixture.map("MATCH (p:Person) RETURN p.gender, COUNT(*) AS c ORDER BY c DESC LIMIT 1");
    Pipeline topK = pipelineEndingAt(plan, PhysicalOperatorType.TOP_K);
    assertEquals(PhysicalOperatorType.AGGREGATE_SCAN, topK.source().type(), plan.explain());
    assertEquals("Order By: c, Expressions: p.gender,c, Skip: 0, Limit: 1", topK.sink().describe());
    Pipeline root = plan.pipelines().getLast();
    assertEquals(PhysicalOperatorType.TOP_K_SCAN, root.source().type());
    assertEquals(List.of(topK), root.dependencies());
    assertFalse(types(root).contains(PhysicalOperatorType.LIMIT), plan.explain());
    assertEquals(3, plan.pipelines().size(), plan.explain());
  }

  /** Change 45 "Skip without limit": the full sort, and the skip operator above its scan. */
  @Test
  void aSkipWithoutALimitKeepsItsSkipOperatorAboveTheFullSort() {
    PhysicalPlan plan = fixture.map("MATCH (p:Person) RETURN p.ID ORDER BY p.ID SKIP 3");
    pipelineEndingAt(plan, PhysicalOperatorType.ORDER_BY);
    Pipeline root = plan.pipelines().getLast();
    assertEquals(PhysicalOperatorType.ORDER_BY_SCAN, root.source().type());
    assertTrue(types(root).contains(PhysicalOperatorType.SKIP), plan.explain());
    assertTrue(plan.explain().contains("SKIP skip=3"), plan.explain());
    assertFalse(root.source().describe().contains("Skip:"), root.source().describe());
  }

  /** Change 45 "Overflowing window": a full sort whose scan applies the window. */
  @Test
  void anOverflowingWindowRunsAsAFullSortWithTheWindowAtItsScan() {
    long half = 1L << 62;
    PhysicalPlan plan =
        fixture.map("MATCH (p:Person) RETURN p.ID ORDER BY p.ID SKIP " + half + " LIMIT " + half);
    Pipeline child = pipelineEndingAt(plan, PhysicalOperatorType.ORDER_BY);
    assertFalse(child.sink().describe().contains("Skip:"), child.sink().describe());
    Pipeline root = plan.pipelines().getLast();
    assertEquals(PhysicalOperatorType.ORDER_BY_SCAN, root.source().type());
    assertTrue(
        root.source().describe().endsWith(", Skip: " + half + ", Limit: " + half),
        root.source().describe());
    for (int threads : new int[] {1, 4}) {
      assertEquals(List.of(), fixture.execute(plan, threads).rows());
    }
  }

  /** The hash-aggregate sink of a mapped query. */
  private static PhysicalOperator aggregateSink(PhysicalPlan plan) {
    return pipelineEndingAt(plan, PhysicalOperatorType.AGGREGATE).sink();
  }

  /**
   * Change 44 "Capped distinct explanation", "Limit 0 records no cap", a limit without a skip, and
   * an aggregate, which never has a cap.
   */
  @Test
  void aDistinctShowsNativesCapAndTheLimitAboveKeepsSkipAndLimit() {
    PhysicalPlan capped = fixture.map("MATCH (p:Person) RETURN DISTINCT p.lastName SKIP 1 LIMIT 2");
    assertTrue(
        aggregateSink(capped).describe().endsWith(" aggregates=[] distinctLimit=3"),
        aggregateSink(capped).describe());
    Pipeline root = capped.pipelines().getLast();
    List<PhysicalOperatorType> types = new ArrayList<>();
    for (PhysicalOperator operator : root.operators()) {
      types.add(operator.type());
    }
    assertEquals(
        List.of(
            PhysicalOperatorType.AGGREGATE_SCAN,
            PhysicalOperatorType.MULTIPLICITY_REDUCER,
            PhysicalOperatorType.SKIP,
            PhysicalOperatorType.LIMIT,
            PhysicalOperatorType.RESULT_COLLECTOR),
        types,
        capped.explain());
    String explain = capped.explain();
    assertTrue(explain.contains("distinctLimit=3"), explain);
    assertTrue(
        fixture
            .map("MATCH (p:Person) RETURN DISTINCT p.lastName LIMIT 2")
            .explain()
            .contains("distinctLimit=2"));
    for (String uncapped :
        List.of(
            "MATCH (p:Person) RETURN DISTINCT p.lastName LIMIT 0",
            "MATCH (p:Person) RETURN DISTINCT p.lastName SKIP 2",
            "MATCH (p:Person) RETURN p.gender, COUNT(*) LIMIT 2")) {
      PhysicalPlan plan = fixture.map(uncapped);
      assertFalse(plan.explain().contains("distinctLimit"), uncapped + "\n" + plan.explain());
    }
    // Limit 0 records no cap: the sink reads the whole input and no worker stops.
    PhysicalPlan zero = fixture.map("MATCH (p:Person) RETURN DISTINCT p.lastName LIMIT 0");
    int sink = aggregateSink(zero).id();
    for (int threads : new int[] {1, 4}) {
      PipelineFixture.Run run = fixture.execute(zero, threads);
      assertEquals(0, run.rows().size());
      assertEquals(250, run.profile().get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, sink));
      assertEquals(0, run.profile().get(QueryProfile.Metric.AGGREGATE_LIMIT_STOPS, sink));
    }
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

  /**
   * Change 113, design D5: the planner keys a distinct or an aggregate on a value's internal ID and
   * carries the value as a payload. The mapper rejects, before any side effect, a node value as a
   * key, a payload that is not a node or relationship value, and a value payload whose layout
   * execution cannot hold; an aggregate with payloads but no key cannot be built.
   */
  @Test
  void graphValueKeysAndPayloadsOutsideTheirPlannedFormAreRejected() {
    String query = "MATCH (a:Person)-[:hasInterest]->(b:Tag) RETURN DISTINCT b";
    LogicalOperator.Distinct distinct =
        (LogicalOperator.Distinct)
            find(
                fixture.optimize(query).root(),
                operator -> operator instanceof LogicalOperator.Distinct);
    assertNotNull(distinct, query);
    BoundExpression.NodeExpression b =
        assertInstanceOf(BoundExpression.NodeExpression.class, distinct.payloads().getFirst());
    long owners = fixture.governor.metrics().snapshot().ownersOutstanding();

    PlannerInvariantException valueKey =
        assertThrows(
            PlannerInvariantException.class,
            () ->
                fixture.mapFragment(
                    new LogicalOperator.Distinct(List.of(b), List.of(), distinct.child())));
    assertEquals("DISTINCT key b of type " + b.type(), valueKey.getMessage());

    BoundExpression.PropertyExpression id = b.properties().getFirst();
    PlannerInvariantException propertyPayload =
        assertThrows(
            PlannerInvariantException.class,
            () ->
                fixture.mapFragment(
                    new LogicalOperator.Distinct(distinct.keys(), List.of(id), distinct.child())));
    assertEquals(
        "DISTINCT payload " + id.render() + " of type " + id.type(), propertyPayload.getMessage());

    // An INTERVAL property is not admitted inside a value, so the value has no execution layout.
    List<LogicalType.StructField> fields =
        new ArrayList<>(((LogicalType.StructTypeInfo) b.type().extraTypeInfo()).fields());
    fields.add(new LogicalType.StructField("span", LogicalType.of(LogicalTypeId.INTERVAL)));
    BoundExpression.NodeExpression unsupported =
        new BoundExpression.NodeExpression(
            b.uniqueName(),
            b.variableName(),
            b.entries(),
            b.properties(),
            b.internalId(),
            LogicalType.node(fields),
            b.label(),
            b.alias(),
            b.span());
    PlannerInvariantException layout =
        assertThrows(
            PlannerInvariantException.class,
            () ->
                fixture.mapFragment(
                    new LogicalOperator.Distinct(
                        distinct.keys(), List.of(unsupported), distinct.child())));
    assertTrue(layout.getMessage().startsWith("DISTINCT payload b of type "), layout.getMessage());

    String grouped = "MATCH (a:Person)-[:hasInterest]->(b:Tag) RETURN b, count(*)";
    LogicalOperator.Aggregate aggregate =
        (LogicalOperator.Aggregate)
            find(
                fixture.optimize(grouped).root(),
                operator -> operator instanceof LogicalOperator.Aggregate);
    assertNotNull(aggregate, grouped);
    PlannerInvariantException aggregateKey =
        assertThrows(
            PlannerInvariantException.class,
            () ->
                fixture.mapFragment(
                    new LogicalOperator.Aggregate(
                        List.of(aggregate.payloads().getFirst()),
                        aggregate.aggregates(),
                        aggregate.child(),
                        aggregate.alternatives())));
    assertEquals("AGGREGATE key b of type " + b.type(), aggregateKey.getMessage());
    PlannerInvariantException aggregatePayload =
        assertThrows(
            PlannerInvariantException.class,
            () ->
                fixture.mapFragment(
                    new LogicalOperator.Aggregate(
                        aggregate.keys(),
                        List.of(id),
                        aggregate.aggregates(),
                        aggregate.child(),
                        aggregate.alternatives())));
    assertEquals(
        "AGGREGATE payload " + id.render() + " of type " + id.type(),
        aggregatePayload.getMessage());
    PlannerInvariantException withoutKeys =
        assertThrows(
            PlannerInvariantException.class,
            () ->
                new LogicalOperator.Aggregate(
                    List.of(),
                    aggregate.payloads(),
                    aggregate.aggregates(),
                    aggregate.child(),
                    aggregate.alternatives()));
    assertEquals("AGGREGATE payloads without keys", withoutKeys.getMessage());
    assertEquals(
        owners, fixture.governor.metrics().snapshot().ownersOutstanding(), "no buffer allocated");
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

  @Test
  void anExtendSplitsExpressionRegionsInsideOnePipeline() {
    PhysicalPlan plan =
        fixture.map(
            "MATCH (a:Person)-[s:studyAt]->(o:Organisation) "
                // Integer addition may overflow, so the extend does not own this conjunct.
                + "WHERE a.firstName = 'First002' AND s.classYear + 1 > 2001 "
                + "RETURN a.ID, s.classYear");
    assertEquals(1, plan.pipelines().size(), plan.explain());
    Pipeline pipeline = plan.pipelines().getFirst();
    List<PhysicalOperatorType> types = new ArrayList<>();
    for (PhysicalOperator operator : pipeline.operators()) {
      types.add(operator.type());
    }
    assertEquals(
        List.of(
            PhysicalOperatorType.SCAN_NODE_TABLE,
            PhysicalOperatorType.FILTER,
            // The extend flattens its bound group in place (change 135.1): no FLATTEN below it.
            PhysicalOperatorType.SCAN_REL_TABLE,
            PhysicalOperatorType.FILTER,
            PhysicalOperatorType.PROJECTION,
            PhysicalOperatorType.RESULT_COLLECTOR),
        types,
        plan.explain());
    List<ExpressionStageRegion> regions = pipeline.expressionStages();
    assertEquals(2, regions.size(), plan.explain());
    int extend = pipeline.operators().get(2).id();
    assertEquals(List.of(pipeline.operators().get(1).id()), regions.get(0).operatorIds());
    assertEquals(
        List.of(pipeline.operators().get(3).id(), pipeline.operators().get(4).id()),
        regions.get(1).operatorIds());
    assertTrue(regions.get(0).operatorIds().getLast() < extend);
    assertTrue(regions.get(1).operatorIds().getFirst() > extend);
    assertFalse(
        regions.get(1).inputs().isEmpty(), "the rel-property filter reads the extend output");
  }

  @Test
  void anExtendOwnsItsErrorFreeRelationshipPredicates() {
    PhysicalPlan plan =
        fixture.map(
            "MATCH (a:Person)-[s:studyAt]->(o:Organisation) "
                + "WHERE s.classYear > 2000 RETURN a.ID, s.classYear");
    for (PhysicalOperator operator : plan.pipelines().getFirst().operators()) {
      assertTrue(operator.type() != PhysicalOperatorType.FILTER, plan.explain());
    }
    assertTrue(
        plan.explain().contains("predicates=[GREATER_THAN(s.classYear,2000)]"), plan.explain());
  }

  @Test
  void conjunctsAboveOneThatMayRaiseStayInTheirFilters() {
    PhysicalPlan plan =
        fixture.map(
            "MATCH (a:Person)-[s:studyAt]->(o:Organisation) "
                + "WHERE s.classYear > 2000 AND s.classYear / 0 > 1 RETURN a.ID");
    String explain = plan.explain();
    int division = explain.indexOf("FILTER predicate=GREATER_THAN(/(s.classYear,0),1)");
    int comparison = explain.indexOf("FILTER predicate=GREATER_THAN(s.classYear,2000)");
    assertTrue(division >= 0, explain);
    // The division applies nearest the extend; the comparison above it may not move below it.
    assertTrue(comparison >= 0 && comparison < division, explain);
    assertFalse(explain.contains(" predicates=["), explain);
  }

  /**
   * Every expression-stage region of the benchmark fragments describes its operators exactly: one
   * step per operator in order, each filter step with the operator's predicate and a row domain
   * that is the chunk of an unflat input (or none for a flat predicate), each projection step with
   * the operator's computed expressions and targets.
   */
  @Test
  void regionStepsCarryTheirOperatorsPredicatesAndTargets() {
    int filters = 0;
    int projections = 0;
    for (var fragment :
        io.github.semyonsinchenko.ladybug4j.main.planner.BenchmarkFragmentEquivalenceTest.fragments(
            fixture)) {
      PhysicalPlan plan = fixture.mapFragment(fragment.root());
      for (Pipeline pipeline : plan.pipelines()) {
        for (ExpressionStageRegion region : pipeline.expressionStages()) {
          for (int i = 0; i < region.steps().size(); i++) {
            ExpressionStageRegion.Step step = region.steps().get(i);
            PhysicalOperator operator = plan.operator(region.operatorIds().get(i));
            switch (step) {
              case ExpressionStageRegion.FilterStep filter -> {
                filters++;
                assertEquals(PhysicalOperatorType.FILTER, operator.type(), plan.explain());
                assertEquals(
                    "predicate=" + filter.predicate().source().renderedText(),
                    operator.describe(),
                    plan.explain());
                TreeSet<Integer> unflat = new TreeSet<>();
                unflatChunks(filter.predicate(), region.flatChunks(), unflat);
                if (unflat.isEmpty()) {
                  assertEquals(-1, filter.rowDomain(), plan.explain());
                } else {
                  assertEquals(1, unflat.size(), "one row domain per filter\n" + plan.explain());
                  assertEquals(unflat.first(), filter.rowDomain(), plan.explain());
                }
              }
              case ExpressionStageRegion.ProjectionStep projection -> {
                projections++;
                assertEquals(PhysicalOperatorType.PROJECTION, operator.type(), plan.explain());
                List<String> evaluated = new ArrayList<>();
                for (ExpressionStageRegion.Computed computed : projection.computed()) {
                  evaluated.add(
                      computed.description().source().renderedText()
                          + "->"
                          + computed.target().chunkPosition()
                          + ":"
                          + computed.target().vectorPosition()
                          + (computed.flat() ? " flat" : ""));
                  assertEquals(
                      computed.flat(),
                      region.flatChunks().contains(computed.target().chunkPosition()),
                      plan.explain());
                }
                assertTrue(
                    operator.describe().contains(" evaluated=" + evaluated + " "),
                    operator.describe());
              }
            }
          }
        }
      }
    }
    assertTrue(
        filters > 0 && projections > 0, filters + " filters, " + projections + " projections");
  }

  private static void unflatChunks(
      io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription description,
      java.util.Set<Integer> flat,
      TreeSet<Integer> unflat) {
    switch (description) {
      case io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription.Reference
              reference -> {
        if (!flat.contains(reference.position().chunkPosition())) {
          unflat.add(reference.position().chunkPosition());
        }
      }
      case io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription.Function
              function -> {
        for (var child : function.children()) {
          unflatChunks(child, flat, unflat);
        }
      }
      default -> {}
    }
  }

  /**
   * A flat-column accumulate over a flattened scan: two pipelines, the parent scanning the table.
   */
  static LogicalOperator accumulatedFragment(PipelineFixture fixture) {
    LogicalOperator flatten =
        find(
            fixture
                .optimize(
                    "MATCH (a:Person)-[s:studyAt]->(o:Organisation) WHERE a.firstName = 'First002' "
                        + "RETURN a.ID, s.classYear")
                .root(),
            operator -> operator.type() == LogicalOperatorType.FLATTEN);
    assertNotNull(flatten);
    return new LogicalOperator.Accumulate(AccumulateType.REGULAR, flatten);
  }

  @Test
  void anAccumulateEndsAChildPipelineScannedByItsParent() {
    LogicalOperator accumulate = accumulatedFragment(fixture);
    PhysicalPlan plan = fixture.mapFragment(accumulate);
    assertEquals(2, plan.pipelines().size(), plan.explain());
    Pipeline child = plan.pipelines().get(0);
    Pipeline parent = plan.pipelines().get(1);
    assertEquals(List.of(child), parent.dependencies());
    assertEquals(PhysicalOperatorType.TABLE_FUNCTION_CALL, parent.source().type());
    assertEquals(child.sink(), parent.source().children().getFirst());
    assertFalse(((ResultCollector) child.sink()).isRoot());
    List<List<Object>> direct =
        sorted(fixture.execute(fixture.mapFragment(accumulate.children().getFirst()), 1).rows());
    for (int threads : new int[] {1, 4}) {
      assertEquals(direct, sorted(fixture.execute(plan, threads).rows()), threads + " workers");
    }
  }

  /**
   * "Optional accumulate stays deferred" and "Accumulate carries no mark": a logical accumulate has
   * only its type, child and schema, so a marked accumulate never reaches mapping and needs no
   * rejection (change 116).
   */
  @Test
  void accumulateCarriesNoMark() {
    List<String> components = new ArrayList<>();
    for (var component : LogicalOperator.Accumulate.class.getRecordComponents()) {
      components.add(component.getName());
    }
    assertEquals(List.of("accumulateType", "child", "schema"), components);
  }

  /**
   * Scenario "Left probe keys are flat", and design D6 of change 117: a left or count join whose
   * probe key is unflat, or a mark join that needs flat probe keys over an unflat one, is a planner
   * invariant violation, never a user diagnostic, and the mapper rejects it before it allocates.
   */
  @ParameterizedTest
  @EnumSource(
      value = JoinType.class,
      names = {"LEFT", "COUNT", "MARK"})
  void joinWithAnUnflatProbeKeyIsAPlannerInvariantViolation(JoinType joinType) {
    BoundExpression.PropertyExpression key =
        new BoundExpression.PropertyExpression(
            BoundExpression.PropertyExpression.INTERNAL_ID,
            "a",
            "a",
            LogicalType.INTERNAL_ID,
            List.of(new BoundExpression.PropertyInfo(7, false, false, -1)),
            null,
            new SourceSpan(0, 0, 1, 0),
            false);
    BoundExpression.SubqueryExpression mark = null;
    if (joinType == JoinType.MARK) {
      LogicalOperator planned =
          fixture.optimize("MATCH (a:Person) WHERE (a)-[:knows]->(:Person) RETURN a.ID").root();
      mark =
          ((LogicalOperator.HashJoin)
                  find(
                      planned,
                      operator ->
                          operator instanceof LogicalOperator.HashJoin j
                              && j.joinType() == JoinType.MARK))
              .mark();
    }
    // An expressions scan puts the key into one unflat group on each side.
    LogicalOperator.HashJoin join =
        new LogicalOperator.HashJoin(
            List.of(key),
            List.of(),
            joinType,
            mark,
            SipInfo.NONE,
            new LogicalOperator.ExpressionsScan(List.of(key)),
            new LogicalOperator.ExpressionsScan(List.of(key)),
            List.of(),
            null);
    if (joinType == JoinType.MARK) {
      assertTrue(join.requireFlatProbeKeys(), "an expressions-scan build key is not unique");
    }
    assertFalse(
        join.probe().schema().group(join.probe().schema().groupPos(key)).flat(),
        "the probe key is unflat");
    long reserved = fixture.governor.outstandingBytes();
    RuntimeException failure =
        assertThrows(RuntimeException.class, () -> fixture.mapFragment(join));
    assertInstanceOf(PlannerInvariantException.class, failure);
    assertFalse(failure instanceof UnsupportedFeatureException, "no user diagnostic");
    assertTrue(failure.getMessage().contains("needs flat probe keys"), failure.getMessage());
    assertEquals(reserved, fixture.governor.outstandingBytes(), "nothing allocated");
  }

  static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort((a, b) -> a.toString().compareTo(b.toString()));
    return copy;
  }
}
