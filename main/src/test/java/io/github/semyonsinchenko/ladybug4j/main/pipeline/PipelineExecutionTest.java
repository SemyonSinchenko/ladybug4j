package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.ResultStream;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.transaction.ReadOnlyTransaction;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Stage-19 execution over native fixture databases: exact-once node-scan morsel coverage with 1, 2,
 * and 8 workers (tasks 4.1), CSR continuation in adjacency order and both directions (4.2),
 * primary-key scans (4.1), single-worker determinism, result transfer, and governor denial (5.1),
 * profile counters (5.4), and steady-state allocation budgets of whole pipelines (4.1-4.4, 5.4).
 */
class PipelineExecutionTest {

  static Path nodeScanDatabase(String name) {
    return PipelineFixture.fixture("node-scan/" + name + "/" + name);
  }

  static Path csrDatabase() {
    return PipelineFixture.fixture("csr-scan/csr-scan-db/csr-scan-db");
  }

  /** The scan subtree of {@code query}'s optimized plan, mapped with its scope as outputs. */
  static PhysicalPlan scanFragment(PipelineFixture fixture, String query) {
    LogicalOperator scan =
        PhysicalMappingTest.find(
            fixture.optimize(query).root(),
            operator -> operator.type() == LogicalOperatorType.SCAN_NODE_TABLE);
    assertNotNull(scan);
    return fixture.mapFragment(scan);
  }

  static PhysicalOperator first(PhysicalPlan plan, PhysicalOperatorType type) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id).type() == type) {
        return plan.operator(id);
      }
    }
    throw new AssertionError("no " + type + " in\n" + plan.explain());
  }

  @ParameterizedTest
  @CsvSource({
    "scan-db, person, 1",
    "scan-db, person, 2",
    "scan-db, person, 8",
    "scan-multi-group-db, big, 1",
    "scan-multi-group-db, big, 2",
    "scan-multi-group-db, big, 8",
    "scan-deletes-db, dl, 1",
    "scan-deletes-db, dl, 8"
  })
  void everyVisibleNodeOffsetIsProducedExactlyOnce(String database, String tableName, int threads) {
    try (PipelineFixture fixture = PipelineFixture.open(nodeScanDatabase(database))) {
      NodeTable table = null;
      for (NodeTable candidate : fixture.nodeTables.values()) {
        if (candidate.tableName().equals(tableName)) {
          table = candidate;
        }
      }
      assertNotNull(table);
      PhysicalPlan plan =
          scanFragment(fixture, "MATCH (n:" + tableName + ") RETURN n." + table.columnName(0));
      // Batch windows are the vector capacity from each morsel's start. At most the chunked-group
      // capacity, so every morsel start, aligned to it, is a window boundary; above it the
      // windows would depend on the morsel split, so a larger capacity runs at that bound.
      int window =
          Math.min(
              ExecutionOptions.DEFAULT_VECTOR_CAPACITY, NativeFormat.CHUNKED_NODE_GROUP_CAPACITY);
      PipelineFixture.Run run =
          fixture.execute(plan, ExecutionOptions.withThreads(threads).withVectorCapacity(window));
      List<Long> offsets = new ArrayList<>();
      for (List<Object> row : run.rows()) {
        InternalId id = (InternalId) row.get(0);
        assertEquals(table.tableId(), id.tableId());
        offsets.add(id.offset());
      }
      offsets.sort(null);
      List<Long> visible = new ArrayList<>();
      long nonEmptyWindows = 0;
      for (int group = 0; group < table.numNodeGroups(); group++) {
        long start = (long) group * NativeFormat.NODE_GROUP_SIZE;
        long end = start + table.numRowsInNodeGroup(group);
        for (long first = start; first < end; first += window) {
          boolean any = false;
          for (long offset = first; offset < Math.min(end, first + window); offset++) {
            if (table.isVisible(offset)) {
              visible.add(offset);
              any = true;
            }
          }
          nonEmptyWindows += any ? 1 : 0;
        }
      }
      assertEquals(visible, offsets, "exact-once coverage of " + tableName);
      int scan = first(plan, PhysicalOperatorType.SCAN_NODE_TABLE).id();
      assertEquals(
          nonEmptyWindows,
          run.profile().get(QueryProfile.Metric.BATCHES, scan),
          "only non-empty batches are emitted");
      assertEquals(visible.size(), run.profile().get(QueryProfile.Metric.OUTPUT_ROWS, scan));
      long groups = table.numNodeGroups();
      long expectedMorsels = groups < threads ? subGroupMorsels(table, threads) : groups;
      assertEquals(expectedMorsels, run.profile().get(QueryProfile.Metric.MORSELS, scan));
    }
  }

  /** Native sub-group morsel count: ranges aligned to 2048 aiming at 8 morsels per thread. */
  private static long subGroupMorsels(NodeTable table, int threads) {
    long total = 0;
    for (int group = 0; group < table.numNodeGroups(); group++) {
      total += table.numRowsInNodeGroup(group);
    }
    long target = (long) threads * 8;
    long size = (total + target - 1) / target;
    size = Math.max(2048, (size + 2047) / 2048 * 2048);
    long morsels = 0;
    for (int group = 0; group < table.numNodeGroups(); group++) {
      morsels += (table.numRowsInNodeGroup(group) + size - 1) / size;
    }
    return morsels;
  }

  @Test
  void aMultiTableScanCoversEveryTableWithItsTableId() {
    try (PipelineFixture fixture = PipelineFixture.open(csrDatabase())) {
      PhysicalPlan plan = scanFragment(fixture, "MATCH (n:person:place) RETURN n.id");
      for (int threads : new int[] {1, 4}) {
        PipelineFixture.Run run = fixture.execute(plan, threads);
        Map<Long, List<Long>> byTable = new java.util.TreeMap<>();
        for (List<Object> row : run.rows()) {
          InternalId id = (InternalId) row.get(0);
          byTable.computeIfAbsent(id.tableId(), ignored -> new ArrayList<>()).add(id.offset());
        }
        assertEquals(2, byTable.size(), plan.explain());
        for (Map.Entry<Long, List<Long>> entry : byTable.entrySet()) {
          NodeTable table = fixture.nodeTables.get(entry.getKey());
          List<Long> offsets = entry.getValue();
          offsets.sort(null);
          assertEquals(table.cardinality(), offsets.size(), table.tableName());
          for (int i = 0; i < offsets.size(); i++) {
            assertEquals(i, offsets.get(i));
          }
        }
      }
    }
  }

  @Test
  void aPrimaryKeyScanEmitsAtMostOneRowAndReportsItsMode() {
    try (PipelineFixture fixture = PipelineFixture.benchmark()) {
      PhysicalPlan hit = fixture.map("MATCH (p:Person) WHERE p.ID = 1000042 RETURN p.firstName");
      PhysicalOperator lookup = first(hit, PhysicalOperatorType.PRIMARY_KEY_SCAN_NODE_TABLE);
      assertEquals(1, lookup.maxParallelism(ExecutionOptions.withThreads(4)));
      PipelineFixture.Run run = fixture.execute(hit, 4);
      assertEquals(List.of(List.of("First001")), run.rows());
      String mode = run.profile().indexMode(lookup.id());
      assertTrue("NATIVE".equals(mode) || "REBUILT".equals(mode), String.valueOf(mode));
      assertEquals(1, run.profile().pipelineWorkers(0));
      PipelineFixture.Run miss =
          fixture.execute(fixture.map("MATCH (p:Person) WHERE p.ID = 7 RETURN p.firstName"), 4);
      assertTrue(miss.rows().isEmpty());
    }
  }

  @SuppressWarnings("unchecked")
  private static List<String> expectedWeights(String direction, int node) {
    Path file =
        BinderFixtures.repositoryRoot()
            .resolve(
                "fixtures/native-v49/csr-scan/csr-scan-db/knows-"
                    + direction
                    + "-list-"
                    + node
                    + ".expected.json");
    if (!java.nio.file.Files.isRegularFile(file)) {
      return List.of();
    }
    Map<String, Object> capture = (Map<String, Object>) BinderFixtures.MiniJson.parse(file);
    int column = ((List<Object>) capture.get("columns")).indexOf("e.w");
    List<String> weights = new ArrayList<>();
    for (Object row : (List<Object>) capture.get("rows")) {
      weights.add((String) ((List<Object>) row).get(column));
    }
    return weights;
  }

  @ParameterizedTest
  @CsvSource({"0", "1", "8", "10", "11", "3099"})
  void highDegreeListsAreEmittedOnceInAdjacencyOrder(int node) {
    try (PipelineFixture fixture = PipelineFixture.open(csrDatabase())) {
      PhysicalPlan forward =
          fixture.map(
              "MATCH (a:person)-[e:knows]->(b:person) WHERE a.id = " + node + " RETURN e.w");
      PipelineFixture.Run run = fixture.execute(forward, 1);
      List<String> weights = new ArrayList<>();
      for (List<Object> row : run.rows()) {
        weights.add(row.get(0).toString());
      }
      assertEquals(expectedWeights("fwd", node), weights, "forward list of " + node);
      int extend = first(forward, PhysicalOperatorType.SCAN_REL_TABLE).id();
      assertEquals(weights.size(), run.profile().get(QueryProfile.Metric.EXPANSIONS, extend));
      PhysicalPlan both =
          fixture.map("MATCH (a:person)-[e:knows]-(b:person) WHERE a.id = " + node + " RETURN e.w");
      List<String> expected = new ArrayList<>(expectedWeights("fwd", node));
      expected.addAll(expectedWeights("bwd", node));
      expected.sort(null);
      for (int threads : new int[] {1, 4}) {
        List<String> all = new ArrayList<>();
        for (List<Object> row : fixture.execute(both, threads).rows()) {
          all.add(row.get(0).toString());
        }
        all.sort(null);
        assertEquals(expected, all, "both directions of " + node);
      }
    }
  }

  @Test
  void theNeighbourGroupStaysUnflatUntilTheCollector() {
    try (PipelineFixture fixture = PipelineFixture.open(csrDatabase())) {
      PhysicalPlan plan =
          fixture.map("MATCH (a:person)-[e:knows]->(b:person) WHERE a.id = 11 RETURN a.id, e.w");
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      PipelineFixture.Run run = fixture.execute(plan, ExecutionOptions.withThreads(1), governor);
      MemoryMetrics.Snapshot copies = governor.metrics().snapshot();
      assertEquals(0, copies.compactedBytes(), "no selection is compacted");
      assertEquals(0, copies.interopCopyBytes(), "no vector data is copied between operators");
      int collector = plan.root().id();
      assertEquals(
          run.rows().size(), run.profile().get(QueryProfile.Metric.FLATTENED_ROWS, collector));
      for (PhysicalOperator operator : plan.pipelines().getFirst().operators()) {
        if (operator.type() == PhysicalOperatorType.FLATTEN) {
          assertTrue(
              operator.describe().contains("chunk 0"),
              "only the bound group is flattened: " + operator.describe());
        }
      }
      int extend = first(plan, PhysicalOperatorType.SCAN_REL_TABLE).id();
      assertTrue(run.profile().get(QueryProfile.Metric.BATCHES, extend) >= 1);
      assertEquals(
          run.profile().get(QueryProfile.Metric.EXPANSIONS, extend),
          run.profile().get(QueryProfile.Metric.SELECTED_ROWS, extend));
    }
  }

  @Test
  void anExtendSkipsBoundNodesWithoutNeighboursInsteadOfEmittingEmptyBatches() {
    try (PipelineFixture fixture = PipelineFixture.benchmark()) {
      PhysicalPlan plan =
          fixture.map("MATCH (p:Person)<-[:commentHasCreator]-(c:Comment) RETURN p.ID");
      PipelineFixture.Run run = fixture.execute(plan, 1);
      int extend = first(plan, PhysicalOperatorType.SCAN_REL_TABLE).id();
      QueryProfile profile = run.profile();
      java.util.Set<Object> creators = new java.util.HashSet<>();
      for (List<Object> row : run.rows()) {
        creators.add(row.getFirst());
      }
      assertTrue(creators.size() < 250, "some persons have no comments: " + creators.size());
      // The extend flattens the bound group in place (change 135.1): every person is exposed once,
      // every person's comments fit one batch, so an extend batch per person with neighbours and
      // none for the others.
      assertEquals(
          250, profile.get(QueryProfile.Metric.FLATTENED_ROWS, extend), "one input per person");
      assertEquals(
          creators.size(),
          profile.get(QueryProfile.Metric.BATCHES, extend),
          "no empty batch for persons without comments");
      assertEquals(run.rows().size(), profile.get(QueryProfile.Metric.EXPANSIONS, extend));
    }
  }

  /**
   * Over the native benchmark database (change 145.1): an extend that owns a conjunct over the
   * bound node's property and its relationship's evaluates it per served parent inside the native
   * relationship scan, and returns, in every mode, the rows of the same conjunct kept in a filter
   * above the extend (a CASE over the IDs the extend cannot own).
   */
  @Test
  void anOwnedBoundSideConjunctReturnsTheRowsOfItsFilter() {
    try (PipelineFixture fixture = PipelineFixture.benchmark()) {
      PhysicalPlan fused =
          fixture.map(
              "MATCH (a:Person)-[s:studyAt]->(o:Organisation)"
                  + " WHERE s.classYear > 2000 + a.ID % 13 RETURN a.ID, o.ID, s.classYear");
      PhysicalPlan filtered =
          fixture.map(
              "MATCH (a:Person)-[s:studyAt]->(o:Organisation) WHERE CASE WHEN id(s) <> id(a)"
                  + " THEN s.classYear - a.ID % 13 ELSE 0 END > 2000"
                  + " RETURN a.ID, o.ID, s.classYear");
      assertTrue(fused.explain().contains(" predicates=["), fused.explain());
      assertTrue(filtered.explain().contains("FILTER predicate="), filtered.explain());
      List<List<Object>> expected = sorted(fixture.execute(filtered, 1).rows());
      assertTrue(!expected.isEmpty(), "the conjunct keeps rows");
      assertTrue(
          expected.size()
              < sorted(
                      fixture
                          .execute(
                              fixture.map(
                                  "MATCH (a:Person)-[s:studyAt]->(o:Organisation) RETURN a.ID,"
                                      + " o.ID, s.classYear"),
                              1)
                          .rows())
                  .size(),
          "the conjunct drops rows");
      assertEquals(expected, sorted(fixture.executeInAllModes(fused, 1).rows()));
      assertEquals(expected, sorted(fixture.execute(fused, 4).rows()));
    }
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort(java.util.Comparator.comparing(Object::toString));
    return copy;
  }

  @Test
  void profileCountersMatchTheWorkAndDoNotDependOnWorkerCount() {
    try (PipelineFixture fixture = PipelineFixture.benchmark()) {
      PhysicalPlan plan = fixture.map("MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID");
      int scan = first(plan, PhysicalOperatorType.SCAN_NODE_TABLE).id();
      int extend = first(plan, PhysicalOperatorType.SCAN_REL_TABLE).id();
      int collector = plan.root().id();
      long[] totals = null;
      for (int threads : new int[] {1, 4}) {
        PipelineFixture.Run run = fixture.execute(plan, threads);
        QueryProfile profile = run.profile();
        assertEquals(
            250, profile.get(QueryProfile.Metric.OUTPUT_ROWS, scan), "visible Person rows");
        long edges = 0;
        for (Map.Entry<Long, io.github.semyonsinchenko.ladybug4j.storage.RelGroup> group :
            fixture.relGroups.entrySet()) {
          if (group.getValue().name().equals("knows")) {
            edges = knowsEdges(fixture);
          }
        }
        assertEquals(edges, profile.get(QueryProfile.Metric.EXPANSIONS, extend), "edges traversed");
        assertEquals(run.rows().size(), profile.get(QueryProfile.Metric.OUTPUT_ROWS, collector));
        assertEquals(run.rows().size(), edges);
        long[] current = {
          profile.total(QueryProfile.Metric.OUTPUT_ROWS),
          profile.total(QueryProfile.Metric.EXPANSIONS),
          profile.total(QueryProfile.Metric.MORSELS),
          profile.total(QueryProfile.Metric.FLATTENED_ROWS)
        };
        if (totals != null) {
          assertTrue(java.util.Arrays.equals(totals, current), "totals independent of workers");
        }
        totals = current;
        assertTrue(profile.render(plan).contains("SCAN_REL_TABLE"));
        // Workers check cancellation once per produced batch, and a source once per morsel too.
        for (PhysicalOperator operator : plan.pipelines().getFirst().operators()) {
          int id = operator.id();
          long checks = profile.get(QueryProfile.Metric.CANCELLATION_CHECKS, id);
          long required =
              operator.isSink()
                  ? profile.get(QueryProfile.Metric.BATCHES, operator.children().getFirst().id())
                  : profile.get(QueryProfile.Metric.BATCHES, id);
          if (operator.isSource()) {
            required += profile.get(QueryProfile.Metric.MORSELS, id);
          }
          assertTrue(checks >= required, operator.type() + " checks=" + checks);
        }
        assertEquals(
            profile.get(QueryProfile.Metric.MORSELS, scan),
            profile.pipelineTotal(plan, 0, QueryProfile.Metric.MORSELS));
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static long knowsEdges(PipelineFixture fixture) {
    Map<String, Object> manifest =
        io.github.semyonsinchenko.ladybug4j.main.planner.OptimizerFixtureDatabase.manifest();
    Map<String, Object> knows =
        io.github.semyonsinchenko.ladybug4j.main.planner.OptimizerFixtureDatabase.object(
            manifest, "database", "relationships", "knows");
    return ((Number) knows.get("edges")).longValue();
  }

  @Test
  void oneWorkerListsRowsInTheSameOrderEveryRun() {
    try (PipelineFixture fixture = PipelineFixture.open(nodeScanDatabase("scan-multi-group-db"))) {
      NodeTable big = fixture.nodeTables.values().iterator().next();
      PhysicalPlan plan = fixture.map("MATCH (n:big) RETURN n." + big.columnName(0));
      List<List<Object>> first = fixture.execute(plan, 1).rows();
      assertEquals(first, fixture.execute(plan, 1).rows());
      assertEquals(big.cardinality(), first.size());
    }
  }

  @Test
  void aDeniedCollectorGrowthFailsWithoutAPartialResultAndRestoresBalances() {
    try (PipelineFixture fixture = PipelineFixture.open(csrDatabase())) {
      PhysicalPlan plan = fixture.map("MATCH (b:bulk) RETURN b.id");
      MemoryGovernor small = new MemoryGovernor(1L << 20, new MemoryMetrics());
      QueryExecutionException failure =
          assertThrows(
              QueryExecutionException.class,
              () -> fixture.execute(plan, ExecutionOptions.withThreads(2), small));
      assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
      Throwable cause = failure.getCause();
      while (cause != null && !(cause instanceof MemoryLimitExceededException)) {
        cause = cause.getCause();
      }
      assertInstanceOf(MemoryLimitExceededException.class, cause, failure.toString());
      assertEquals(0, small.outstandingBytes(), "every byte returned to the governor");
      MemoryMetrics.Snapshot balances = small.metrics().snapshot();
      assertEquals(0, balances.ownersOutstanding());
      assertEquals(0, balances.leasesOutstanding());
      assertEquals(1, fixture.file.outstandingLeases(), "only the page cache's lease is left");
      assertEquals(0, fixture.pageCache.status().outstandingPins(), "no page pin left");
    }
  }

  /**
   * Change 44 "Early stop releases its resources": a distinct capped at one group stops each worker
   * after its first batch, over a node scan and over a CSR extend, with the scan morsel unfinished.
   * The stopped workers end through the ordinary sink path: every page pin, lease, owner, and
   * governor byte returns, and the query scope closes without a leak report.
   */
  @Test
  void anEarlyStoppedDistinctReleasesItsInputsResources() {
    try (PipelineFixture fixture = PipelineFixture.benchmark()) {
      for (String query :
          List.of(
              "MATCH (p:Person) RETURN DISTINCT p.gender LIMIT 1",
              "MATCH (a:Person)-[:knows]->(b:Person) RETURN DISTINCT a.gender, b.gender LIMIT 1")) {
        PhysicalPlan plan = fixture.map(query);
        int sink = first(plan, PhysicalOperatorType.AGGREGATE).id();
        assertTrue(plan.explain().contains("distinctLimit=1"), plan.explain());
        for (int threads : new int[] {1, 4}) {
          String label = query + " with " + threads + " workers";
          MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
          PipelineFixture.Run run =
              fixture.execute(plan, ExecutionOptions.withThreads(threads), governor);
          assertEquals(1, run.rows().size(), label);
          QueryProfile profile = run.profile();
          long stops = profile.get(QueryProfile.Metric.AGGREGATE_LIMIT_STOPS, sink);
          assertTrue(stops >= 1 && stops <= threads, label + ": " + stops + " stops");
          assertEquals(
              1,
              profile.get(QueryProfile.Metric.EARLY_COMPLETIONS, sink),
              label + ": the cap completes the pipeline once");
          assertTrue(profile.get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, sink) < 250, label);
          assertEquals(0, governor.outstandingBytes(), label + ": governor bytes");
          MemoryMetrics.Snapshot balances = governor.metrics().snapshot();
          assertEquals(0, balances.ownersOutstanding(), label + ": owners");
          assertEquals(0, balances.leasesOutstanding(), label + ": leases");
          assertEquals(1, fixture.file.outstandingLeases(), "only the page cache's lease is left");
          assertEquals(0, fixture.pageCache.status().outstandingPins(), label + ": page pins");
        }
      }
    }
  }

  /**
   * Change 46 task 4.1: an existence check {@code COUNT(*) > 0} maps to {@code LIMIT 1} below the
   * simple aggregate and returns the same Boolean with any worker count. A match completes the
   * pipeline early once; no match reads the whole input, counts no completion, and still returns
   * one row {@code false}. Either way the aggregate finalizes once into exactly one row.
   */
  @Test
  void anExistenceCheckReturnsTheSameBooleanWithAndWithoutAMatch() {
    try (PipelineFixture fixture = PipelineFixture.benchmark()) {
      for (boolean matches : new boolean[] {true, false}) {
        String name = matches ? "First000" : "NoSuchName";
        String query = "MATCH (p:Person) WHERE p.firstName = '" + name + "' RETURN COUNT(*) > 0";
        PhysicalPlan plan = fixture.map(query);
        PhysicalOperator aggregate = first(plan, PhysicalOperatorType.AGGREGATE);
        PhysicalOperator limit = first(plan, PhysicalOperatorType.LIMIT);
        assertEquals(limit, aggregate.children().getFirst(), plan.explain());
        assertTrue(plan.explain().contains("LIMIT limit=1"), plan.explain());
        for (int threads : new int[] {1, 4}) {
          for (int round = 0; round < 5; round++) {
            String label = query + " with " + threads + " workers, round " + round;
            MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
            PipelineFixture.Run run =
                fixture.execute(plan, ExecutionOptions.withThreads(threads), governor);
            assertEquals(List.of(List.of(matches)), run.rows(), label);
            QueryProfile profile = run.profile();
            assertEquals(
                matches ? 1 : 0,
                profile.get(QueryProfile.Metric.EARLY_COMPLETIONS, limit.id()),
                label);
            if (!matches) {
              assertEquals(0, profile.total(QueryProfile.Metric.EARLY_COMPLETIONS), label);
              assertEquals(0, profile.total(QueryProfile.Metric.EARLY_COMPLETION_STOPS), label);
            }
            assertEquals(0, governor.outstandingBytes(), label + ": governor bytes");
            assertEquals(0, fixture.pageCache.status().outstandingPins(), label + ": page pins");
          }
        }
      }
    }
  }

  /**
   * Change 46 task 4.3: a filter below a limit, as an existence check and as a plain {@code LIMIT},
   * runs on generated stages with the scalar rows and early-completion counts.
   */
  @Test
  void generatedFiltersBelowALimitCompleteLikeTheScalarPath() {
    try (PipelineFixture fixture = PipelineFixture.open(nodeScanDatabase("scan-multi-group-db"))) {
      for (String query :
          List.of(
              "MATCH (n:big) WHERE n.v > 1000 RETURN COUNT(*) > 0",
              "MATCH (n:big) WHERE n.v < 0 RETURN COUNT(*) > 0",
              "MATCH (n:big) WHERE n.v > 1000 RETURN n.id LIMIT 3")) {
        PhysicalPlan plan = fixture.map(query);
        int limit = first(plan, PhysicalOperatorType.LIMIT).id();
        // Which rows a multi-worker LIMIT returns varies; an existence check's Boolean does not.
        int[] workerCounts = query.contains("COUNT") ? new int[] {1, 4} : new int[] {1};
        for (int threads : workerCounts) {
          PipelineFixture.Run run = fixture.executeInAllModes(plan, threads);
          boolean matches = !query.contains("< 0");
          assertEquals(
              matches ? 1 : 0,
              run.profile().get(QueryProfile.Metric.EARLY_COMPLETIONS, limit),
              query + " with " + threads + " workers");
          if (query.contains("COUNT")) {
            assertEquals(List.of(List.of(matches)), run.rows(), query);
          } else {
            assertEquals(3, run.rows().size(), query);
          }
        }
        assertTrue(
            fixture.codegenStatus.get(plan.explain()).containsValue("GENERATED"),
            query + ": " + fixture.codegenStatus.get(plan.explain()));
      }
    }
  }

  /**
   * Change 46 task 4.2: {@code LIMIT 1} over a multi-group scan with 4 workers completes its
   * pipeline while other workers hold open storage ranges. Every governor byte, owner, lease, and
   * page pin returns to its baseline, the query scope closes without a leak report, and the scan
   * claims fewer morsels than the table has.
   */
  @Test
  void aCompletedLimitReleasesEveryWorkersResources() {
    try (PipelineFixture fixture = PipelineFixture.open(nodeScanDatabase("scan-multi-group-db"))) {
      PhysicalPlan plan = fixture.map("MATCH (n:big) WHERE n.v >= 0 RETURN n.id LIMIT 1");
      PhysicalPlan unlimited = fixture.map("MATCH (n:big) WHERE n.v >= 0 RETURN n.id");
      int scan = first(plan, PhysicalOperatorType.SCAN_NODE_TABLE).id();
      int limit = first(plan, PhysicalOperatorType.LIMIT).id();
      long allMorsels =
          fixture
              .execute(unlimited, 4)
              .profile()
              .get(
                  QueryProfile.Metric.MORSELS,
                  first(unlimited, PhysicalOperatorType.SCAN_NODE_TABLE).id());
      assertTrue(allMorsels > 4, "a multi-morsel scan: " + allMorsels);
      for (int round = 0; round < 5; round++) {
        MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
        PipelineFixture.Run run = fixture.execute(plan, ExecutionOptions.withThreads(4), governor);
        assertEquals(1, run.rows().size());
        QueryProfile profile = run.profile();
        assertEquals(1, profile.get(QueryProfile.Metric.EARLY_COMPLETIONS, limit));
        long stops = profile.total(QueryProfile.Metric.EARLY_COMPLETION_STOPS);
        assertTrue(stops >= 1 && stops <= 4, stops + " stops");
        assertTrue(
            profile.get(QueryProfile.Metric.MORSELS, scan) < allMorsels,
            profile.get(QueryProfile.Metric.MORSELS, scan) + " of " + allMorsels + " morsels");
        assertEquals(0, governor.outstandingBytes(), "governor bytes");
        MemoryMetrics.Snapshot balances = governor.metrics().snapshot();
        assertEquals(0, balances.ownersOutstanding(), "owners");
        assertEquals(0, balances.leasesOutstanding(), "leases");
        assertEquals(1, fixture.file.outstandingLeases(), "only the page cache's lease is left");
        assertEquals(0, fixture.pageCache.status().outstandingPins(), "page pins");
      }
    }
  }

  /**
   * Change 46 task 4.2: a streamed root pipeline with {@code LIMIT 10} and 4 workers delivers
   * exactly 10 rows through its {@link ResultStream} and then ends normally.
   */
  @Test
  void aStreamedLimitEndsItsStreamNormally() {
    try (PipelineFixture fixture = PipelineFixture.open(nodeScanDatabase("scan-multi-group-db"));
        TaskScheduler scheduler = TaskScheduler.create(4)) {
      PhysicalPlan plan = fixture.map("MATCH (n:big) RETURN n.id LIMIT 10");
      int limit = first(plan, PhysicalOperatorType.LIMIT).id();
      for (int round = 0; round < 5; round++) {
        MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
        try (ReadOnlyTransaction transaction = ReadOnlyTransaction.open(fixture.file)) {
          MemoryScope queryScope = MemoryScope.create("query", ScopeRole.QUERY);
          ExecutionContext context =
              ExecutionContext.create(
                  transaction, governor, queryScope, ExecutionOptions.withThreads(4));
          long rows = 0;
          try (ResultBatches.Stream stream = ResultBatches.start(scheduler, plan, context)) {
            while (true) {
              try (ResultBatch batch = stream.stream().next()) {
                if (batch == null) {
                  break;
                }
                rows += batch.rowCount();
              }
            }
            assertTrue(stream.stream().productionEnded());
            assertTrue(stream.stream().productionSucceeded(), "the stream ended normally");
            assertEquals(
                1, stream.stream().profile().get(QueryProfile.Metric.EARLY_COMPLETIONS, limit));
          } finally {
            queryScope.close();
          }
          assertEquals(10, rows);
        }
        assertEquals(0, governor.outstandingBytes(), "governor bytes");
        assertEquals(0, fixture.pageCache.status().outstandingPins(), "page pins");
      }
    }
  }

  /**
   * Change 45 task 4.2: a top-k with limit 0 stores nothing and stops each worker after its first
   * batch, over a node scan and over a CSR extend, with the scan morsel unfinished. The workers end
   * through the ordinary sink path: every page pin, lease, owner, and governor byte returns, and
   * the query scope closes without a leak report.
   */
  @Test
  void aLimitZeroTopKStopsAfterItsFirstBatchAndReleasesItsInputsResources() {
    try (PipelineFixture fixture = PipelineFixture.benchmark()) {
      for (String query :
          List.of(
              "MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT 0",
              "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID ORDER BY b.ID LIMIT 0")) {
        PhysicalPlan plan = fixture.map(query);
        int sink = first(plan, PhysicalOperatorType.TOP_K).id();
        for (int threads : new int[] {1, 4}) {
          String label = query + " with " + threads + " workers";
          MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
          PipelineFixture.Run run =
              fixture.execute(plan, ExecutionOptions.withThreads(threads), governor);
          assertEquals(0, run.rows().size(), label);
          QueryProfile profile = run.profile();
          long batches = profile.get(QueryProfile.Metric.BATCHES, sink);
          assertTrue(batches >= 1 && batches <= threads, label + ": " + batches + " batches");
          assertEquals(0, profile.get(QueryProfile.Metric.ORDER_BY_ROWS_STORED, sink), label);
          assertEquals(0, governor.outstandingBytes(), label + ": governor bytes");
          MemoryMetrics.Snapshot balances = governor.metrics().snapshot();
          assertEquals(0, balances.ownersOutstanding(), label + ": owners");
          assertEquals(0, balances.leasesOutstanding(), label + ": leases");
          assertEquals(1, fixture.file.outstandingLeases(), "only the page cache's lease is left");
          assertEquals(0, fixture.pageCache.status().outstandingPins(), label + ": page pins");
        }
      }
    }
  }

  @Test
  void aResultStaysReadableAfterItsQueryScopeClosedUntilItIsClosed() {
    try (PipelineFixture fixture = PipelineFixture.open(csrDatabase())) {
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      PipelineFixture.Run run =
          fixture.execute(
              fixture.map("MATCH (p:person) RETURN p.id"),
              ExecutionOptions.withThreads(4),
              governor);
      assertEquals(3100, run.rows().size());
      assertEquals(0, governor.outstandingBytes(), "the closed result released its buffers");
    }
  }

  /**
   * Whole-pipeline steady state: the per-batch heap allocation of a single worker, differenced
   * between a 2-batch and a 65-batch input of the same plan shape so per-task setup cancels, stays
   * within the documented per-operator shell constant, and no native buffer is allocated per batch.
   */
  @ParameterizedTest
  @CsvSource({
    // `n.id + 1` may overflow; the conjuncts keep every row, so a node scan that also takes them
    // (change 135.15) stops sampling them and every batch reaches the fallible filters.
    "'MATCH (n:%s) WHERE n.id + 1 > n.id RETURN n.id', 4",
    "'MATCH (n:%s) WHERE n.id + 1 >= n.id AND n.id + 1 > n.id RETURN n.id', 4",
    "'MATCH (n:%s) RETURN n.id SKIP 1000000 LIMIT 1', 6"
  })
  void steadyStateBatchesStayWithinTheShellBudget(String shape, int operators) {
    try (PipelineFixture fixture = PipelineFixture.open(csrDatabase())) {
      PhysicalPlan small = fixture.map(shape.formatted("person"));
      PhysicalPlan large = fixture.map(shape.formatted("bulk"));
      PipelineFixture.Measured few = fixture.measure(small, 5);
      PipelineFixture.Measured many = fixture.measure(large, 5);
      int scanSmall = first(small, PhysicalOperatorType.SCAN_NODE_TABLE).id();
      int scanLarge = first(large, PhysicalOperatorType.SCAN_NODE_TABLE).id();
      long batches =
          many.run().profile().get(QueryProfile.Metric.BATCHES, scanLarge)
              - few.run().profile().get(QueryProfile.Metric.BATCHES, scanSmall);
      assertTrue(batches >= 60, "batches " + batches + "\n" + large.explain());
      long perBatch = Math.max(0, (many.workerBytes() - few.workerBytes()) / batches);
      long budget = operators * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
      assertTrue(
          perBatch <= budget,
          shape
              + ": "
              + perBatch
              + " heap bytes per batch, budget "
              + budget
              + "\n"
              + large.explain());
      assertEquals(
          few.ownersAllocated(),
          many.ownersAllocated(),
          shape + ": native allocations must not grow with the batch count");
    }
  }

  /**
   * Scan-predicate steady state (change 126): a scan whose predicate rejects every row emits no
   * batch, so the per-batch heap allocation is differenced over the scanned 2048-row batches of a
   * small and a large table; it stays within the scan's shell constant, and no native buffer is
   * allocated per batch.
   */
  @Test
  void scanPredicateBatchesStayWithinTheShellBudget() {
    try (PipelineFixture fixture = PipelineFixture.open(csrDatabase())) {
      String shape = "MATCH (n:%s) WHERE n.id < 0 AND n.id > 0 RETURN n.id";
      PhysicalPlan small = fixture.map(shape.formatted("person"));
      PhysicalPlan large = fixture.map(shape.formatted("bulk"));
      assertTrue(large.explain().contains("scanPredicates="), "the predicates run in the scan");
      long smallBatches = scannedBatches(fixture, "person");
      long largeBatches = scannedBatches(fixture, "bulk");
      PipelineFixture.Measured few = fixture.measure(small, 5);
      PipelineFixture.Measured many = fixture.measure(large, 5);
      assertTrue(many.run().rows().isEmpty(), "no row passes");
      long batches = largeBatches - smallBatches;
      assertTrue(batches >= 60, "batches " + batches);
      long perBatch = Math.max(0, (many.workerBytes() - few.workerBytes()) / batches);
      long budget = OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
      assertTrue(
          perBatch <= budget,
          perBatch + " heap bytes per scanned batch, budget " + budget + "\n" + large.explain());
      assertEquals(
          few.ownersAllocated(),
          many.ownersAllocated(),
          "native allocations must not grow with the batch count");
    }
  }

  /** The batches an unfiltered scan of {@code table} emits. */
  private static long scannedBatches(PipelineFixture fixture, String table) {
    PhysicalPlan plan = fixture.map("MATCH (n:%s) RETURN n.id".formatted(table));
    PipelineFixture.Measured run = fixture.measure(plan, 1);
    return run.run()
        .profile()
        .get(QueryProfile.Metric.BATCHES, first(plan, PhysicalOperatorType.SCAN_NODE_TABLE).id());
  }

  /**
   * Extend steady state: every flattened bound row re-initializes the CSR scan and pulls one
   * neighbor batch; differenced between {@code person}/{@code knows} (3,100 bound rows) and {@code
   * bulk}/{@code bulkrel} (131,080 bound rows), the heap allocated per bound batch stays within the
   * extend (which flattens the bound group in place, change 135.1), projection, reducer, and skip
   * shell constants, with no native allocation.
   */
  @Test
  void extendBatchesStayWithinTheShellBudget() {
    try (PipelineFixture fixture = PipelineFixture.open(csrDatabase())) {
      String shape = "MATCH (a:%s)-[:%s]->(b) RETURN a.id SKIP 100000000 LIMIT 1";
      PhysicalPlan small = fixture.map(shape.formatted("person", "knows"));
      PhysicalPlan large = fixture.map(shape.formatted("bulk", "bulkrel"));
      PipelineFixture.Measured few = fixture.measure(small, 3);
      PipelineFixture.Measured many = fixture.measure(large, 3);
      int flattenSmall = first(small, PhysicalOperatorType.SCAN_REL_TABLE).id();
      int flattenLarge = first(large, PhysicalOperatorType.SCAN_REL_TABLE).id();
      long bound =
          many.run().profile().get(QueryProfile.Metric.FLATTENED_ROWS, flattenLarge)
              - few.run().profile().get(QueryProfile.Metric.FLATTENED_ROWS, flattenSmall);
      assertTrue(bound > 100_000, "bound rows " + bound);
      long perBound = Math.max(0, (many.workerBytes() - few.workerBytes()) / bound);
      long budget = 4 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
      assertTrue(perBound <= budget, perBound + " heap bytes per bound batch, budget " + budget);
      assertEquals(few.ownersAllocated(), many.ownersAllocated(), "no native allocation per batch");
    }
  }
}
