package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.PrimaryKeyIndex;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.scan.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.ReadOnlyTransaction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The primary-key lookup join executes as native {@code QueryPrimaryKeyLookup} does for an
 * internal-ID key (task 8.3): over the deletion fixture {@code scan-deletes-db}, a hand-built outer
 * side feeds one flat key per batch, and only the visible rows of the lookup's table produce output
 * with their properties; null keys, keys of another table, offsets at or past the committed row
 * count, and deleted rows produce none. No primary-key index is loaded or probed, every outer row
 * counts one lookup, one and four workers agree, and cancellation and closing a stream early
 * release every lease, pin, and governor byte. A steady-state lookup allocates within the per-batch
 * shell budget and no native memory.
 */
class QueryPrimaryKeyLookupExecutionTest {

  private static final int SOURCE = 0;
  private static final int LOOKUP = 1;

  /** The outer side: one flat internal ID per batch from a fixed key list, shared by workers. */
  private static final class KeySource implements PhysicalOperator {

    private final long[] tableIds;
    private final long[] offsets;
    private final boolean[] nulls;
    private final int cancelAt;
    private final int hash = 31 * SOURCE;

    KeySource(long[] tableIds, long[] offsets, boolean[] nulls, int cancelAt) {
      this.tableIds = tableIds;
      this.offsets = offsets;
      this.nulls = nulls;
      this.cancelAt = cancelAt;
    }

    @Override
    public int id() {
      return SOURCE;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.TABLE_FUNCTION_CALL;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of();
    }

    @Override
    public boolean isSource() {
      return true;
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new Cursor();
    }

    private static final class Cursor implements OperatorSharedState {
      final AtomicInteger next = new AtomicInteger();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      Cursor cursor = (Cursor) worker.execution().sharedState(SOURCE);
      DataChunk chunk = worker.chunk(0);
      ValueVector ids =
          ValueVector.allocate(
              VectorLayout.internalId(true),
              chunk.capacity(),
              chunk.state(),
              worker.governor(),
              worker.scope());
      try {
        chunk.setVector(0, ids);
      } catch (RuntimeException failure) {
        ids.close();
        throw failure;
      }
      return new StreamingState(SOURCE, worker) {
        @Override
        public boolean next() {
          int row = cursor.next.getAndIncrement();
          if (row >= offsets.length) {
            worker.morsels().sourceExhausted();
            return false;
          }
          if (row == cancelAt) {
            worker.execution().cancel();
          }
          worker.morsels().morselClaimed(SOURCE, row, row + 1L, null);
          chunk.reset(1);
          VectorView view = ids.openWriteView(0, 1);
          if (nulls[row]) {
            view.setNull(0);
          } else {
            view.setValid(0);
            view.setId(0, tableIds[row], offsets[row]);
          }
          chunk.setFlatSingleValue(0);
          chunk.setCount(1);
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "keys=" + offsets.length;
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object other) {
      return this == other;
    }
  }

  /** The keys of one run and the rows they must produce, in key order. */
  private record Keys(long[] tableIds, long[] offsets, boolean[] nulls, List<List<Object>> rows) {}

  private static PipelineFixture open() {
    return PipelineFixture.open(NativeFixtures.path("node-scan/scan-deletes-db/scan-deletes-db"));
  }

  private static NodeTable dl(PipelineFixture fixture) {
    for (NodeTable table : fixture.nodeTables.values()) {
      if (table.tableName().equals("dl")) {
        return table;
      }
    }
    throw new AssertionError("no dl table");
  }

  private static int column(NodeTable table, String name) {
    for (int column = 0; column < table.columnCount(); column++) {
      if (table.columnName(column).equals(name)) {
        return column;
      }
    }
    throw new AssertionError("no column " + name);
  }

  /** {@code v} by visible offset, read by the node scan of {@code MATCH (n:dl) RETURN n.v}. */
  private static Map<Long, Object> visibleValues(PipelineFixture fixture) {
    LogicalOperator scan = fixture.optimize("MATCH (n:dl) RETURN n.v").root();
    while (!scan.children().isEmpty()) {
      scan = scan.children().getFirst();
    }
    Map<Long, Object> values = new HashMap<>();
    for (List<Object> row : fixture.execute(fixture.mapFragment(scan), 1).rows()) {
      values.put(((InternalId) row.get(0)).offset(), row.get(1));
    }
    return values;
  }

  private static PhysicalPlan plan(NodeTable table, Keys keys, int cancelAt) {
    ResultSetDescriptor descriptor =
        new ResultSetDescriptor(
            List.of(
                new ResultSetDescriptor.ChunkDescriptor(
                    false,
                    true,
                    List.of("k", "v"),
                    List.of(LogicalTypeId.INTERNAL_ID, LogicalTypeId.INT64),
                    false)));
    KeySource source = new KeySource(keys.tableIds(), keys.offsets(), keys.nulls(), cancelAt);
    QueryPrimaryKeyLookup lookup =
        new QueryPrimaryKeyLookup(
            LOOKUP,
            source,
            "n",
            table,
            new DataPos(0, 0),
            List.of(NodeTable.INTERNAL_ID_COLUMN_ID, column(table, "v")),
            List.of(new DataPos(0, 1)),
            new int[] {0});
    ResultCollector collector =
        new ResultCollector(
            2,
            lookup,
            true,
            List.of("k", "v"),
            List.of(LogicalTypeId.INTERNAL_ID, LogicalTypeId.INT64),
            List.of(new DataPos(0, 0), new DataPos(0, 1)),
            new int[] {0},
            descriptor);
    List<PhysicalOperator> operators = List.of(source, lookup, collector);
    Pipeline pipeline = new Pipeline(0, operators, List.of(), descriptor, List.of());
    return new PhysicalPlan(collector, List.of(pipeline), operators, List.of("k", "v"));
  }

  /**
   * Visible keys spread over several vector windows and revisited out of order, interleaved with
   * every kind of key that must miss.
   */
  private static Keys mixedKeys(NodeTable table, Map<Long, Object> visible) {
    long rows = table.cardinality();
    List<Long> deleted = new ArrayList<>();
    for (long offset = 0; offset < rows && deleted.size() < 4; offset++) {
      if (!visible.containsKey(offset)) {
        deleted.add(offset);
      }
    }
    assertEquals(4, deleted.size(), "the fixture has deleted rows");
    List<long[]> keys = new ArrayList<>();
    long other = table.tableId() + 1;
    long[] probes = {
      5, 6, 3000, 2047, 2048, rows - 1, 0, 4100, 6, deleted.get(0), deleted.get(1), 2049, 5000
    };
    for (long offset : probes) {
      keys.add(new long[] {table.tableId(), offset, 0});
    }
    keys.add(2, new long[] {table.tableId(), 0, 1});
    keys.add(4, new long[] {other, 5, 0});
    keys.add(6, new long[] {table.tableId(), rows, 0});
    keys.add(7, new long[] {table.tableId(), rows + 5000, 0});
    keys.add(9, new long[] {table.tableId(), -1, 0});
    keys.add(new long[] {table.tableId(), deleted.get(2), 0});
    keys.add(new long[] {table.tableId(), 0, 1});
    keys.add(new long[] {table.tableId(), deleted.get(3), 0});
    long[] tableIds = new long[keys.size()];
    long[] offsets = new long[keys.size()];
    boolean[] nulls = new boolean[keys.size()];
    List<List<Object>> expected = new ArrayList<>();
    for (int i = 0; i < keys.size(); i++) {
      tableIds[i] = keys.get(i)[0];
      offsets[i] = keys.get(i)[1];
      nulls[i] = keys.get(i)[2] == 1;
      if (!nulls[i] && tableIds[i] == table.tableId() && visible.containsKey(offsets[i])) {
        expected.add(List.of(new InternalId(tableIds[i], offsets[i]), visible.get(offsets[i])));
      }
    }
    return new Keys(tableIds, offsets, nulls, expected);
  }

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> result = new ArrayList<>();
    for (List<Object> row : rows) {
      result.add(row.toString());
    }
    result.sort(null);
    return result;
  }

  @Test
  void onlyVisibleRowsOfTheLookupTableProduceOutput() {
    try (PipelineFixture fixture = open()) {
      NodeTable table = dl(fixture);
      Map<Long, Object> visible = visibleValues(fixture);
      Keys keys = mixedKeys(table, visible);
      assertTrue(keys.rows().size() >= 10 && keys.rows().size() < keys.offsets().length);
      PhysicalPlan plan = plan(table, keys, -1);
      for (int threads : new int[] {1, 4}) {
        MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
        PipelineFixture.Run run =
            fixture.execute(plan, ExecutionOptions.withThreads(threads), governor);
        String label = threads + " workers";
        if (threads == 1) {
          assertEquals(keys.rows(), run.rows(), label);
        } else {
          assertEquals(sorted(keys.rows()), sorted(run.rows()), label);
        }
        QueryProfile profile = run.profile();
        assertEquals(
            keys.offsets().length,
            profile.get(QueryProfile.Metric.LOOKUPS, LOOKUP),
            label + ": one lookup per flat outer row");
        assertEquals(keys.rows().size(), profile.get(QueryProfile.Metric.MATCHES, LOOKUP), label);
        assertEquals(
            keys.rows().size(), profile.get(QueryProfile.Metric.OUTPUT_ROWS, LOOKUP), label);
        assertEquals(0, governor.outstandingBytes(), label + ": governor bytes");
        assertEquals(1, fixture.file.outstandingLeases(), label + ": file leases");
        assertEquals(0, fixture.pageCache.status().outstandingPins(), label + ": page pins");
      }
      assertNoIndexUsed(fixture, table);
      assertTrue(plan.explain().contains("QUERY_PRIMARY_KEY_LOOKUP table=dl"), plan.explain());
    }
  }

  /**
   * The lookup-join decision reads native facts only: whatever primary-key index mode the
   * statistics record for the looked-up table, the chosen plan is the same lookup join, it returns
   * the native result, and the looked-up table's index is never loaded.
   */
  @Test
  void everyIndexModeGivesTheSameLookupWithoutAnIndexProbe() {
    String query =
        "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) WHERE c.ID = 2000005"
            + " RETURN c.ID, p.firstName, p.lastName;";
    try (PipelineFixture fixture = NativeFixtures.benchmarkPipeline()) {
      BoundStatement statement = fixture.bind(query);
      PlannerStatistics collected = fixture.collector.collect(statement);
      NodeTable person = null;
      for (NodeTable table : fixture.nodeTables.values()) {
        person = table.tableName().equals("Person") ? table : person;
      }
      assertNotNull(person);
      List<PrimaryKeyIndex> modes =
          List.of(
              PrimaryKeyIndex.of(
                  io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode.NATIVE),
              PrimaryKeyIndex.of(
                  io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode.REBUILT),
              PrimaryKeyIndex.scan("index unavailable"));
      LogicalPlan first = null;
      for (PrimaryKeyIndex mode : modes) {
        Map<Long, NodeTableStatistics> nodes = new HashMap<>(collected.nodeTables());
        NodeTableStatistics stats = nodes.get(person.tableId());
        nodes.put(
            person.tableId(),
            new NodeTableStatistics(
                stats.tableId(),
                stats.cardinality(),
                stats.distinctValues(),
                stats.ranges(),
                mode,
                stats.source()));
        PlannerStatistics statistics =
            new PlannerStatistics(collected.snapshotId(), nodes, collected.relGroups());
        LogicalPlan plan =
            Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId()).plan();
        first = first == null ? plan : first;
        assertEquals(first.explain(), plan.explain(), mode.toString());
        PhysicalPlan physical = PhysicalMapper.map(plan, fixture.storage);
        assertTrue(physical.explain().contains("QUERY_PRIMARY_KEY_LOOKUP"), physical.explain());
        for (int threads : new int[] {1, 4}) {
          assertEquals(
              List.of(List.of(2000005L, "First017", "Last263")),
              fixture.execute(physical, threads).rows(),
              mode + " with " + threads + " workers");
        }
      }
      assertNoIndexUsed(fixture, person);
    }
  }

  /** The lookup resolves offsets directly: the table's primary-key index is never loaded. */
  private static void assertNoIndexUsed(PipelineFixture fixture, NodeTable table) {
    var descriptor = fixture.indexes.descriptor(table.tableId(), "_PK");
    assertNotNull(descriptor);
    assertEquals(IndexAccessMode.SCAN, descriptor.effectiveMode(), descriptor.toString());
  }

  @Test
  void cancellationDuringTheLookupsReleasesEverything() {
    try (PipelineFixture fixture = open()) {
      NodeTable table = dl(fixture);
      Keys keys = mixedKeys(table, visibleValues(fixture));
      PhysicalPlan plan = plan(table, keys, 5);
      for (int threads : new int[] {1, 4}) {
        MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
        QueryExecutionException failure =
            assertThrows(
                QueryExecutionException.class,
                () -> fixture.execute(plan, ExecutionOptions.withThreads(threads), governor));
        assertEquals(QueryExecutionException.CANCELLED, failure.diagnosticId());
        assertEquals(0, governor.outstandingBytes(), threads + " workers: governor bytes");
        MemoryMetrics.Snapshot balances = governor.metrics().snapshot();
        assertEquals(0, balances.ownersOutstanding(), threads + " workers: owners");
        assertEquals(0, balances.leasesOutstanding(), threads + " workers: leases");
        assertEquals(1, fixture.file.outstandingLeases(), threads + " workers: file leases");
        assertEquals(0, fixture.pageCache.status().outstandingPins(), threads + " workers: pins");
      }
    }
  }

  @Test
  void aStreamClosedBeforeItsBatchReleasesTheBatchLast() {
    try (PipelineFixture fixture = open()) {
      NodeTable table = dl(fixture);
      Keys keys = mixedKeys(table, visibleValues(fixture));
      PhysicalPlan plan = plan(table, keys, -1);
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(2);
          ReadOnlyTransaction transaction =
              ReadOnlyTransaction.open(fixture.file.acquireQuerySnapshot())) {
        MemoryScope scope = MemoryScope.create("lookup-close-order", ScopeRole.QUERY);
        ResultBatch batch;
        try {
          ExecutionContext context =
              ExecutionContext.create(
                  transaction, governor, scope, ExecutionOptions.withThreads(2));
          ResultBatches.Stream stream = ResultBatches.start(scheduler, plan, context);
          batch = stream.stream().next();
          stream.close();
        } finally {
          scope.close();
        }
        assertNotNull(batch, "a first batch before the stream closes");
        batch.close();
      }
      assertEquals(0, governor.outstandingBytes(), "governor bytes");
      assertEquals(0, governor.metrics().snapshot().leasesOutstanding(), "leases");
      assertEquals(1, fixture.file.outstandingLeases(), "file leases");
      assertEquals(0, fixture.pageCache.status().outstandingPins(), "page pins");
    }
  }

  /**
   * Steady state: differenced between a short and a long key list of the same plan, the heap
   * allocated per outer row (one batch each through the source, the lookup, and the collector)
   * stays within three operators' shell constants, and no native buffer is allocated per row. The
   * keys alternate between two vector windows, so every lookup decodes its row afresh.
   */
  @Test
  void steadyStateLookupsStayWithinTheShellBudget() {
    try (PipelineFixture fixture = open()) {
      NodeTable table = dl(fixture);
      Map<Long, Object> visible = visibleValues(fixture);
      PhysicalPlan few = plan(table, alternating(table, visible, 64), -1);
      PhysicalPlan many = plan(table, alternating(table, visible, 4096 + 64), -1);
      PipelineFixture.Measured small = fixture.measure(few, 3);
      PipelineFixture.Measured large = fixture.measure(many, 3);
      long rows =
          large.run().profile().get(QueryProfile.Metric.LOOKUPS, LOOKUP)
              - small.run().profile().get(QueryProfile.Metric.LOOKUPS, LOOKUP);
      assertEquals(4096, rows);
      long perRow = Math.max(0, (large.workerBytes() - small.workerBytes()) / rows);
      long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
      assertTrue(perRow <= budget, perRow + " heap bytes per lookup, budget " + budget);
      assertEquals(
          small.ownersAllocated(), large.ownersAllocated(), "no native allocation per lookup");
    }
  }

  /** {@code count} visible keys alternating between the first and the second vector window. */
  private static Keys alternating(NodeTable table, Map<Long, Object> visible, int count) {
    long[] candidates = new long[2];
    candidates[0] = firstVisibleFrom(visible, 0);
    candidates[1] = firstVisibleFrom(visible, 2048);
    long[] tableIds = new long[count];
    long[] offsets = new long[count];
    for (int i = 0; i < count; i++) {
      tableIds[i] = table.tableId();
      offsets[i] = candidates[i & 1];
    }
    return new Keys(tableIds, offsets, new boolean[count], List.of());
  }

  private static long firstVisibleFrom(Map<Long, Object> visible, long start) {
    for (long offset = start; ; offset++) {
      if (visible.containsKey(offset)) {
        return offset;
      }
    }
  }
}
