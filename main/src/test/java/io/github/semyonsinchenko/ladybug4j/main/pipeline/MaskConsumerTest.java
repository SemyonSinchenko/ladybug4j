package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskKeyType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.join.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableScanState;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Semi-mask consumers on the {@code csr-scan-db} fixture. A node scan of {@code bulk} (131,080 rows
 * in two node groups) is masked by the filtered {@code bulk} offsets of a semi-join's build side:
 * it emits exactly the masked offsets, skips morsels and ranges without a masked offset before
 * reading their pages, and emits nothing for an empty mask. An extension over {@code knows} is
 * masked by the filtered neighbor offsets: it drops masked-out neighbors and returns the unmasked
 * plan's result. Both consumers stay within the shell budget per batch with no native allocation
 * per batch.
 */
class MaskConsumerTest {

  private static PipelineFixture fixture;

  @BeforeAll
  static void open() {
    fixture = PipelineFixture.open(NativeFixtures.bulkDatabase());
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
    // An always-true filter with the fixed non-equality estimate 0.1: an ordered comparison would
    // be estimated from the id range as keeping every row, and the planner would then extend from
    // b instead, leaving no extension to b to mask.
    return extendJoin(node, rel, "a.id <> -1", threshold, skipEverything);
  }

  /** {@link #extendJoin(String, String, long, boolean)} with the probe's bound nodes filtered. */
  static LogicalOperator extendJoin(
      String node, String rel, String probePredicate, long threshold, boolean skipEverything) {
    LogicalOperator neighbours =
        fixture
            .optimize(
                "MATCH (a:%s)-[:%s]->(b:%s) WHERE %s RETURN a.id, b.id"
                    .formatted(node, rel, node, probePredicate))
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
    // 100 masks part of the first 2,048-row window; 2,048 masks exactly that window.
    for (int threshold : new int[] {100, 2048}) {
      PhysicalPlan masked = fixture.mapFragment(bulkSemiJoin(threshold, false));
      PhysicalPlan unmasked =
          fixture.mapFragment(HashJoinPipelineTest.strip(bulkSemiJoin(threshold, false)));
      int scan = target(masked);
      assertEquals(PhysicalOperatorType.SCAN_NODE_TABLE, masked.operator(scan).type());
      int unmaskedScan =
          PipelineExecutionTest.first(unmasked, PhysicalOperatorType.SCAN_NODE_TABLE).id();
      long windowPages = pagesReadUnmasked("bulk", "id", 2048);
      for (int threads : new int[] {1, 4}) {
        String label = threshold + " masked, " + threads + " workers";
        // Page reads are bounded per run, so every run starts from a cold page cache.
        // Pins the default capacity: the masked offsets lie in the first window of the default.
        ExecutionOptions options =
            ExecutionOptions.withThreads(threads)
                .withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY);
        fixture.coldStart();
        PipelineFixture.Run with = fixture.execute(masked, options);
        fixture.coldStart();
        PipelineFixture.Run without = fixture.execute(unmasked, options);
        assertEquals(sorted(without), sorted(with), label);
        assertEquals(threshold, with.rows().size(), label);
        for (List<Object> row : with.rows()) {
          assertTrue(((InternalId) row.getFirst()).offset() < threshold, row.toString());
        }
        QueryProfile profile = with.profile();
        assertEquals(
            threshold, profile.get(QueryProfile.Metric.MASK_SET_OFFSETS, masker(masked)), label);
        assertEquals(
            threshold,
            profile.get(QueryProfile.Metric.OUTPUT_ROWS, scan),
            label + ": the masked scan emits exactly the masked offsets");
        assertEquals(
            131_080,
            without.profile().get(QueryProfile.Metric.OUTPUT_ROWS, unmaskedScan),
            label + ": the unmasked scan emits every row");
        assertEquals(
            profile.get(QueryProfile.Metric.MORSELS, scan) - 1,
            profile.get(QueryProfile.Metric.MASK_GROUPS_SKIPPED, scan),
            label + ": every morsel but the first holds no masked offset and is never opened");
        assertTrue(
            profile.get(QueryProfile.Metric.MASK_PAGES_SKIPPED, scan) > 0,
            label + ": the first morsel's unmasked windows are skipped before any page read");
        // The build side scans the same table first, and the shared page cache serves its pages to
        // the probe, so the probe's file reads are bounded by the masked window but may be zero.
        long pagesRead = profile.get(QueryProfile.Metric.PAGES_READ, scan);
        assertTrue(
            pagesRead <= windowPages,
            label + ": " + pagesRead + " pages, the masked window has " + windowPages);
      }
    }
  }

  /**
   * The pages an unmasked storage scan of the internal ID and {@code column} reads for the rows
   * {@code [0, end)} of {@code table}, where {@code end} is window-aligned.
   */
  private static long pagesReadUnmasked(String table, String column, long end) {
    NodeTable nodes = null;
    for (NodeTable candidate : fixture.nodeTables.values()) {
      if (candidate.tableName().equals(table)) {
        nodes = candidate;
      }
    }
    assertNotNull(nodes, table);
    int columnId = -1;
    for (int id = 0; id < nodes.columnCount(); id++) {
      if (nodes.columnName(id).equals(column)) {
        columnId = id;
      }
    }
    assertTrue(columnId >= 0, column);
    fixture.coldStart();
    try (MemoryScope scope = MemoryScope.create("pages-read-reference", ScopeRole.QUERY);
        NodeTableScanState scan =
            nodes.scan(
                fixture.file.acquireReadSnapshot(),
                List.of(NodeTable.INTERNAL_ID_COLUMN_ID, columnId),
                fixture.governor,
                scope);
        DataChunk chunk =
            DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, fixture.governor, scope)) {
      for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
        chunk.setVector(
            slot,
            ValueVector.allocate(
                scan.vectorLayouts().get(slot),
                chunk.capacity(),
                chunk.state(),
                fixture.governor,
                scope));
      }
      scan.openRange(0, end);
      long rows = 0;
      while (scan.next(chunk)) {
        rows += chunk.rowCount();
      }
      assertEquals(end, rows);
      return scan.metrics().pagesRead();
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
    // The mask adds no flatten: the probe pipeline is unchanged and the neighbour group, the
    // probe key's group, stays unflat into the probe.
    assertEquals(
        operatorTypes(pipelineOf(unmasked, unmaskedExtend)),
        operatorTypes(pipelineOf(masked, extend)),
        masked.explain());
    String describe = masked.operator(extend).describe();
    int neighbourChunk =
        Integer.parseInt(describe.substring(describe.lastIndexOf("out=chunk ") + 10).trim());
    assertFalse(
        pipelineOf(masked, extend).descriptor().chunks().get(neighbourChunk).flat(),
        masked.explain());
    assertTrue(
        PipelineExecutionTest.first(masked, PhysicalOperatorType.HASH_JOIN_PROBE)
            .describe()
            .contains("key=unflat"),
        masked.explain());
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
      assertEquals(
          kept,
          with.profile().get(QueryProfile.Metric.OUTPUT_ROWS, extend),
          "one factorized tuple per kept neighbor of a flat bound row: the packed group remains");
      assertTrue(
          total(masked, with.profile(), QueryProfile.Metric.FLATTENED_ROWS)
              <= total(unmasked, without.profile(), QueryProfile.Metric.FLATTENED_ROWS),
          "the mask flattens nothing extra");
      assertTrue(
          total(masked, with.profile(), QueryProfile.Metric.BYTES_COPIED)
              <= total(unmasked, without.profile(), QueryProfile.Metric.BYTES_COPIED),
          "the mask compacts nothing extra");
    }
  }

  /**
   * Exact neighbour filtering of one bound node, from the fixture's {@code knows} edges: person 2
   * has neighbours 3, 4, and 5, and person 4 three parallel edges to 5. The mask holds the persons
   * with {@code id < 5}. Person 2 keeps exactly 3 and 4 and filters one edge, and person 4 keeps
   * nothing and filters three.
   */
  @Test
  void aMaskedExtensionEmitsExactlyTheMaskedNeighboursOfABoundNode() {
    record Case(int source, List<Long> kept, long filtered) {}
    for (Case expected : List.of(new Case(2, List.of(3L, 4L), 1), new Case(4, List.of(), 3))) {
      PhysicalPlan masked =
          fixture.mapFragment(
              extendJoin("person", "knows", "a.id = " + expected.source(), 5, false));
      int extend = target(masked);
      assertEquals(PhysicalOperatorType.SCAN_REL_TABLE, masked.operator(extend).type());
      for (int threads : new int[] {1, 4}) {
        String label = "person " + expected.source() + ", " + threads + " workers";
        PipelineFixture.Run run = fixture.execute(masked, threads);
        List<Long> neighbours = new ArrayList<>();
        for (List<Object> row : run.rows()) {
          // The fragment's scope: a._ID, a.id, b._ID, b.id.
          assertEquals((long) expected.source(), row.get(1), label + ": " + row);
          assertEquals(((InternalId) row.get(2)).offset(), row.get(3), "ids equal offsets");
          neighbours.add((Long) row.get(3));
        }
        neighbours.sort(null);
        assertEquals(expected.kept(), neighbours, label);
        QueryProfile profile = run.profile();
        assertEquals(
            expected.kept().size(), profile.get(QueryProfile.Metric.EXPANSIONS, extend), label);
        assertEquals(
            expected.filtered(),
            profile.get(QueryProfile.Metric.MASK_EDGES_FILTERED, extend),
            label);
      }
    }
  }

  private static long total(PhysicalPlan plan, QueryProfile profile, QueryProfile.Metric metric) {
    long total = 0;
    for (int id = 0; id < plan.operatorCount(); id++) {
      total += profile.get(metric, id);
    }
    return total;
  }

  private static Pipeline pipelineOf(PhysicalPlan plan, int operator) {
    for (Pipeline pipeline : plan.pipelines()) {
      if (pipeline.operators().contains(plan.operator(operator))) {
        return pipeline;
      }
    }
    throw new AssertionError("operator #" + operator + " is in no pipeline");
  }

  private static List<PhysicalOperatorType> operatorTypes(Pipeline pipeline) {
    List<PhysicalOperatorType> types = new ArrayList<>();
    for (PhysicalOperator operator : pipeline.operators()) {
      types.add(operator.type());
    }
    return types;
  }

  /** Per extra batch of the masked scan, between a sparse and a dense mask of one plan shape. */
  private static void assertScanBudget(int operators) {
    ExecutionOptions options = budgetOptions();
    PhysicalPlan few = fixture.mapFragment(bulkSemiJoin(4096, true));
    PhysicalPlan many = fixture.mapFragment(bulkSemiJoin(122_880, true));
    PipelineFixture.Measured small = fixture.measure(few, 3, options);
    PipelineFixture.Measured large = fixture.measure(many, 3, options);
    long batches =
        large.run().profile().get(QueryProfile.Metric.BATCHES, target(many))
            - small.run().profile().get(QueryProfile.Metric.BATCHES, target(few));
    assertBudget(small, large, few, many, batches, operators);
  }

  /**
   * Per extra bound row of the masked extension, between {@code person}/{@code knows} (3,100 bound
   * rows) and {@code bulk}/{@code bulkrel} (131,080 bound rows) with the same small mask.
   */
  private static void assertExtendBudget(int operators) {
    ExecutionOptions options = budgetOptions();
    PhysicalPlan few = fixture.mapFragment(extendJoin("person", "knows", 5, true));
    PhysicalPlan many = fixture.mapFragment(extendJoin("bulk", "bulkrel", 5, true));
    PipelineFixture.Measured small = fixture.measure(few, 3, options);
    PipelineFixture.Measured large = fixture.measure(many, 3, options);
    int flattenFew = PipelineExecutionTest.first(few, PhysicalOperatorType.SCAN_REL_TABLE).id();
    int flattenMany = PipelineExecutionTest.first(many, PhysicalOperatorType.SCAN_REL_TABLE).id();
    long bound =
        large.run().profile().get(QueryProfile.Metric.FLATTENED_ROWS, flattenMany)
            - small.run().profile().get(QueryProfile.Metric.FLATTENED_ROWS, flattenFew);
    assertBudget(small, large, few, many, bound, operators);
  }

  /** One worker and one hash-table partition, whose chunks double from 256 rows up to 2^17. */
  private static ExecutionOptions budgetOptions() {
    // Pins the default capacity: the counted batches are vectors of the default.
    return ExecutionOptions.withThreads(1)
        .withJoinChunkShift(17)
        .withHashPartitionBits(0)
        .withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY);
  }

  /**
   * The chunks one worker opens for {@code rows} entries of one partition under {@link
   * #budgetOptions()}: 256 rows, doubling up to 2^17.
   */
  private static long chunks(long rows) {
    long chunks = 0;
    long capacity = 256;
    for (long held = 0; held < rows; held += capacity, capacity = Math.min(capacity * 2, 1 << 17)) {
      chunks++;
    }
    return chunks;
  }

  private static long buildRows(PhysicalPlan plan, PipelineFixture.Measured measured) {
    int build = PipelineExecutionTest.first(plan, PhysicalOperatorType.HASH_JOIN_BUILD).id();
    return measured.run().profile().get(QueryProfile.Metric.BUILD_ROWS, build);
  }

  /**
   * Native allocations grow only where the larger build opens more hash-table chunks, one owner
   * each (the entry region with the node-ID key's validity, table-ID, and offset buffers); heap
   * bytes per extra batch stay within the shell budget.
   */
  private static void assertBudget(
      PipelineFixture.Measured small,
      PipelineFixture.Measured large,
      PhysicalPlan few,
      PhysicalPlan many,
      long batches,
      int operators) {
    assertTrue(batches >= 50, "batches " + batches);
    long newChunks = chunks(buildRows(many, large)) - chunks(buildRows(few, small));
    assertEquals(
        small.ownersAllocated() + newChunks,
        large.ownersAllocated(),
        "native allocations only at hash-table chunk boundaries");
    long perBatch = Math.max(0, (large.workerBytes() - small.workerBytes()) / batches);
    long budget = operators * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    assertTrue(perBatch <= budget, perBatch + " heap bytes per batch, budget " + budget);
  }

  @Test
  void bothMaskConsumersStayWithinTheShellBudgetPerBatch() {
    // Probe pipeline: masked scan, probe, skip, collector.
    assertScanBudget(4);
    // Probe pipeline: scan, filter, masked extension flattening its bound group in place,
    // probe, skip, collector.
    assertExtendBudget(6);
  }
}
