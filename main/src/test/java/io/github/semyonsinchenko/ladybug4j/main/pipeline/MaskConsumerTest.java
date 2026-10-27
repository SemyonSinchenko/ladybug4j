package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskKeyType;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.SipInfo;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.SemiMasker;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Semi-mask consumers on the {@code csr-scan-db} fixture (task 4.2). A node scan of {@code bulk}
 * (131,080 rows in two node groups) is masked by the filtered {@code bulk} offsets of a semi-join's
 * build side: it emits exactly the masked offsets, skips morsels and ranges without a masked offset
 * before reading their pages, and emits nothing for an empty mask. An extension over {@code knows}
 * is masked by the filtered neighbor offsets: it drops masked-out neighbors and returns the
 * unmasked plan's result. Both consumers stay within the shell budget per batch with no native
 * allocation per batch.
 */
class MaskConsumerTest {

  private static PipelineFixture fixture;

  @BeforeAll
  static void open() {
    fixture = PipelineFixture.open(PipelineExecutionTest.csrDatabase());
  }

  @AfterAll
  static void close() {
    fixture.close();
  }

  private static <T extends LogicalOperator> T find(LogicalOperator root, Class<T> type) {
    return type.cast(PhysicalMappingTest.find(root, type::isInstance));
  }

  /**
   * A build-to-probe semi-join of {@code bulk} with itself: the probe scans every row, the build
   * keeps rows with {@code id < threshold} and masks the probe scan. Ids equal offsets.
   */
  static LogicalOperator bulkSemiJoin(long threshold, boolean skipEverything) {
    LogicalOperator.ScanNodeTable probe =
        find(
            fixture.optimize("MATCH (b:bulk) RETURN b.id").root(),
            LogicalOperator.ScanNodeTable.class);
    LogicalOperator.Filter build =
        find(
            fixture.optimize("MATCH (b:bulk) WHERE b.id < " + threshold + " RETURN b.id").root(),
            LogicalOperator.Filter.class);
    PropertyExpression key = probe.node().internalId();
    LogicalOperator join =
        new LogicalOperator.HashJoin(
            List.of(key),
            JoinType.INNER,
            SipInfo.BUILD_TO_PROBE,
            probe,
            new LogicalOperator.SemiMasker(
                SemiMaskKeyType.NODE, SemiMaskTargetType.SCAN_NODE, key, probe.tableIds(), build),
            List.of(),
            null);
    return skipEverything
        ? new LogicalOperator.Limit(OptionalLong.of(1_000_000_000L), OptionalLong.empty(), join)
        : join;
  }

  /**
   * A build-to-probe join on {@code b._ID}: the probe extends every {@code node} over {@code rel},
   * the build keeps {@code node} rows with {@code id < threshold} and masks the extension's
   * neighbors.
   */
  static LogicalOperator extendJoin(
      String node, String rel, long threshold, boolean skipEverything) {
    LogicalOperator neighbours =
        fixture
            .optimize(
                "MATCH (a:%s)-[:%s]->(b:%s) WHERE a.id < 1000000 RETURN a.id, b.id"
                    .formatted(node, rel, node))
            .root();
    LogicalOperator.Extend extend =
        (LogicalOperator.Extend)
            PhysicalMappingTest.find(
                neighbours,
                operator ->
                    operator instanceof LogicalOperator.Extend candidate
                        && candidate.nbrNode().variableName().equals("b"));
    LogicalOperator filtered =
        fixture
            .optimize(
                "MATCH (a:%s)-[:%s]->(b:%s) WHERE b.id < %d RETURN a.id, b.id"
                    .formatted(node, rel, node, threshold))
            .root();
    LogicalOperator.Filter build =
        (LogicalOperator.Filter)
            PhysicalMappingTest.find(
                filtered,
                operator ->
                    operator instanceof LogicalOperator.Filter filter
                        && filter.predicate().render().contains("b.id"));
    PropertyExpression key = extend.nbrNode().internalId();
    LogicalOperator join =
        new LogicalOperator.HashJoin(
            List.of(key),
            JoinType.INNER,
            SipInfo.BUILD_TO_PROBE,
            extend,
            new LogicalOperator.SemiMasker(
                SemiMaskKeyType.NODE,
                key,
                List.of(extend.nbrNode().entries().getFirst().oid().value()),
                List.of(extend.rel().uniqueName()),
                build),
            List.of(),
            null);
    return skipEverything
        ? new LogicalOperator.Limit(OptionalLong.of(1_000_000_000L), OptionalLong.empty(), join)
        : join;
  }

  private static int target(PhysicalPlan plan) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id) instanceof SemiMasker masker) {
        return masker.targetIds().getFirst();
      }
    }
    throw new AssertionError("no semi masker in\n" + plan.explain());
  }

  private static int masker(PhysicalPlan plan) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id).type() == PhysicalOperatorType.SEMI_MASKER) {
        return id;
      }
    }
    throw new AssertionError("no semi masker in\n" + plan.explain());
  }

  private static List<String> sorted(PipelineFixture.Run run) {
    List<String> rows = new ArrayList<>();
    for (List<Object> row : run.rows()) {
      rows.add(row.toString());
    }
    rows.sort(null);
    return rows;
  }

  @Test
  void aMaskedNodeScanEmitsExactlyTheMaskedOffsetsAndSkipsUnmaskedRanges() {
    PhysicalPlan masked = fixture.mapFragment(bulkSemiJoin(100, false));
    PhysicalPlan unmasked =
        fixture.mapFragment(HashJoinPipelineTest.strip(bulkSemiJoin(100, false)));
    int scan = target(masked);
    assertEquals(PhysicalOperatorType.SCAN_NODE_TABLE, masked.operator(scan).type());
    int unmaskedScan =
        PipelineExecutionTest.first(unmasked, PhysicalOperatorType.SCAN_NODE_TABLE).id();
    for (int threads : new int[] {1, 4}) {
      PipelineFixture.Run with = fixture.execute(masked, threads);
      PipelineFixture.Run without = fixture.execute(unmasked, threads);
      assertEquals(sorted(without), sorted(with));
      assertEquals(100, with.rows().size());
      for (List<Object> row : with.rows()) {
        assertTrue(((InternalId) row.getFirst()).offset() < 100, row.toString());
      }
      QueryProfile profile = with.profile();
      assertEquals(100, profile.get(QueryProfile.Metric.MASK_SET_OFFSETS, masker(masked)));
      assertEquals(
          100,
          profile.get(QueryProfile.Metric.OUTPUT_ROWS, scan),
          "the masked scan emits exactly the masked offsets");
      assertEquals(
          131_080,
          without.profile().get(QueryProfile.Metric.OUTPUT_ROWS, unmaskedScan),
          "the unmasked scan emits every row");
      assertTrue(
          profile.get(QueryProfile.Metric.MASK_GROUPS_SKIPPED, scan) > 0,
          "the second node group holds no masked offset and is skipped before it opens");
      assertTrue(
          profile.get(QueryProfile.Metric.MASK_GROUPS_SKIPPED, scan)
                  + profile.get(QueryProfile.Metric.MASK_PAGES_SKIPPED, scan)
              > 0);
      assertTrue(
          profile.get(QueryProfile.Metric.PAGES_READ, scan)
              < without.profile().get(QueryProfile.Metric.PAGES_READ, unmaskedScan),
          "skipped ranges read no property page");
    }
  }

  @Test
  void anEmptyMaskMakesItsScanEmitNothingAndReadNoPage() {
    PhysicalPlan plan = fixture.mapFragment(bulkSemiJoin(-1, false));
    int scan = target(plan);
    for (int threads : new int[] {1, 4}) {
      PipelineFixture.Run run = fixture.execute(plan, threads);
      assertEquals(List.of(), run.rows());
      assertEquals(0, run.profile().get(QueryProfile.Metric.OUTPUT_ROWS, scan));
      assertEquals(0, run.profile().get(QueryProfile.Metric.PAGES_READ, scan));
      assertEquals(
          run.profile().get(QueryProfile.Metric.MORSELS, scan),
          run.profile().get(QueryProfile.Metric.MASK_GROUPS_SKIPPED, scan),
          "every morsel is skipped");
    }
  }

  @Test
  void aMaskedExtensionDropsMaskedOutNeighborsAndKeepsTheResult() {
    // The fixture's knows edges reach persons 0-14 only.
    PhysicalPlan masked = fixture.mapFragment(extendJoin("person", "knows", 5, false));
    PhysicalPlan unmasked =
        fixture.mapFragment(HashJoinPipelineTest.strip(extendJoin("person", "knows", 5, false)));
    int extend = target(masked);
    assertEquals(PhysicalOperatorType.SCAN_REL_TABLE, masked.operator(extend).type());
    int unmaskedExtend =
        PipelineExecutionTest.first(unmasked, PhysicalOperatorType.SCAN_REL_TABLE).id();
    for (int threads : new int[] {1, 4}) {
      PipelineFixture.Run with = fixture.execute(masked, threads);
      PipelineFixture.Run without = fixture.execute(unmasked, threads);
      assertEquals(sorted(without), sorted(with));
      assertTrue(with.rows().size() > 0, "rows " + with.rows().size());
      long kept = with.profile().get(QueryProfile.Metric.EXPANSIONS, extend);
      long filtered = with.profile().get(QueryProfile.Metric.MASK_EDGES_FILTERED, extend);
      long all = without.profile().get(QueryProfile.Metric.EXPANSIONS, unmaskedExtend);
      assertEquals(with.rows().size(), kept, "every kept neighbor joins its unique build row");
      assertTrue(filtered > 0, "masked-out neighbors are reported");
      assertEquals(all, kept + filtered, "kept and filtered neighbors cover the adjacency");
    }
  }

  /** Per extra batch of the masked scan, between a sparse and a dense mask of one plan shape. */
  private static void assertScanBudget(int operators) {
    ExecutionOptions options = ExecutionOptions.withThreads(1).withJoinChunkShift(17);
    PhysicalPlan few = fixture.mapFragment(bulkSemiJoin(4096, true));
    PhysicalPlan many = fixture.mapFragment(bulkSemiJoin(122_880, true));
    PipelineFixture.Measured small = fixture.measure(few, 3, options);
    PipelineFixture.Measured large = fixture.measure(many, 3, options);
    long batches =
        large.run().profile().get(QueryProfile.Metric.BATCHES, target(many))
            - small.run().profile().get(QueryProfile.Metric.BATCHES, target(few));
    assertBudget(small, large, batches, operators);
  }

  /**
   * Per extra bound row of the masked extension, between {@code person}/{@code knows} (3,100 bound
   * rows) and {@code bulk}/{@code bulkrel} (131,080 bound rows) with the same small mask.
   */
  private static void assertExtendBudget(int operators) {
    ExecutionOptions options = ExecutionOptions.withThreads(1).withJoinChunkShift(17);
    PhysicalPlan few = fixture.mapFragment(extendJoin("person", "knows", 5, true));
    PhysicalPlan many = fixture.mapFragment(extendJoin("bulk", "bulkrel", 5, true));
    PipelineFixture.Measured small = fixture.measure(few, 3, options);
    PipelineFixture.Measured large = fixture.measure(many, 3, options);
    int flattenFew = PipelineExecutionTest.first(few, PhysicalOperatorType.FLATTEN).id();
    int flattenMany = PipelineExecutionTest.first(many, PhysicalOperatorType.FLATTEN).id();
    long bound =
        large.run().profile().get(QueryProfile.Metric.FLATTENED_ROWS, flattenMany)
            - small.run().profile().get(QueryProfile.Metric.FLATTENED_ROWS, flattenFew);
    assertBudget(small, large, bound, operators);
  }

  private static void assertBudget(
      PipelineFixture.Measured small, PipelineFixture.Measured large, long batches, int operators) {
    assertTrue(batches >= 50, "batches " + batches);
    assertEquals(
        small.ownersAllocated(),
        large.ownersAllocated(),
        "native allocations must not grow with the batch count");
    long perBatch = Math.max(0, (large.workerBytes() - small.workerBytes()) / batches);
    long budget = operators * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    assertTrue(perBatch <= budget, perBatch + " heap bytes per batch, budget " + budget);
  }

  @Test
  void bothMaskConsumersStayWithinTheShellBudgetPerBatch() {
    // Probe pipeline: masked scan, probe, skip, collector.
    assertScanBudget(4);
    // Probe pipeline: scan, filter, flatten, masked extension, probe, skip, collector.
    assertExtendBudget(7);
  }
}
