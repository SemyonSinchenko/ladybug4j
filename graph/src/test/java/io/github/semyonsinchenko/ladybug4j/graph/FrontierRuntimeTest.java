package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectorCapacity;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkPool;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FrontierRuntimeTest {
  @TempDir Path directory;

  static InMemoryTables.Builder graph(int n) {
    Object[] ids = new Object[n];
    for (int i = 0; i < n; i++) ids[i] = (long) i;
    return InMemoryTables.builder(
            new TestCatalog()
                .node("N", "id", property("id", LogicalTypeId.INT64))
                .rel(
                    "E",
                    "N",
                    "N",
                    TestCatalog.StoredDirections.BOTH,
                    TestCatalog.Multiplicity.MANY,
                    TestCatalog.Multiplicity.MANY,
                    property("ts", LogicalTypeId.INT64)))
        .column("N", "id", ids);
  }

  final class Environment implements AutoCloseable {
    final MemoryMetrics metrics = new MemoryMetrics();
    final MemoryGovernor governor;
    final MemoryScope scope = MemoryScope.create("test", ScopeRole.QUERY);
    final PageFile file;
    final ReadSnapshot snapshot;

    Environment() throws Exception {
      this(1L << 30);
    }

    Environment(long limit) throws Exception {
      governor = new MemoryGovernor(limit, metrics);
      Path path = Files.createTempFile(directory, "empty-", ".db");
      Files.write(path, new byte[NativeFormat.PAGE_SIZE]);
      Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis() - 3_600_000));
      file = PageFile.open(path);
      snapshot = file.acquireReadSnapshot();
    }

    DataChunk chunk(VectorLayout... layouts) {
      DataChunk chunk = DataChunk.create(2048, governor, scope);
      for (int i = 0; i < layouts.length; i++)
        chunk.setVector(i, ValueVector.allocate(layouts[i], 2048, chunk.state(), governor, scope));
      return chunk;
    }

    DataChunk sources(boolean mult, int state, long offset) {
      VectorLayout[] layouts = new VectorLayout[1 + (mult ? 1 : 0) + state];
      layouts[0] = VectorLayout.internalId(false);
      Arrays.fill(layouts, 1, layouts.length, VectorLayout.fixedWidth(8, false));
      DataChunk source = chunk(layouts);
      source.reset(1);
      source.vector(0).openWriteView(0, 1).setId(0, 0, offset);
      for (int i = 1; i < layouts.length; i++) source.vector(i).setLong(0, 1);
      return source;
    }

    FrontierRuntime runtime(
        InMemoryTables tables, int n, RecursiveRun policy, int workers, EdgeStepFactory step) {
      return runtime(tables, n, policy, workers, step, TestVectorCapacity.rows());
    }

    FrontierRuntime runtime(
        InMemoryTables tables,
        int n,
        RecursiveRun policy,
        int workers,
        EdgeStepFactory step,
        int vectorCapacity) {
      return new FrontierRuntime(
          new RecursiveGraph(
              List.of(new RecursiveGraph.NodeExtent(0, n - 1)),
              List.of(
                  new RecursiveGraph.RelStep(
                      tables.relTable("E"), List.of(RelDirection.FWD), 0, 0, List.of(0, 2)))),
          policy,
          snapshot,
          governor,
          scope,
          workers,
          vectorCapacity,
          step);
    }

    @Override
    public void close() {
      scope.close();
      file.close();
      assertEquals(0, governor.outstandingBytes());
      governor.close();
    }
  }

  static final class Executor implements LevelExecutor, AutoCloseable {
    final int slots;
    final ExecutorService pool;
    int rounds;
    final java.util.List<Thread> threads = new java.util.concurrent.CopyOnWriteArrayList<>();
    final com.sun.management.ThreadMXBean allocations =
        (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();

    long workerAllocatedBytes() {
      long total = 0;
      for (Thread thread : threads)
        total += Math.max(0, allocations.getThreadAllocatedBytes(thread.threadId()));
      return total;
    }

    Executor(int slots) {
      this.slots = slots;
      pool =
          Executors.newFixedThreadPool(
              slots,
              job -> {
                Thread thread = new Thread(job);
                threads.add(thread);
                return thread;
              });
    }

    @Override
    public int slots() {
      return slots;
    }

    @Override
    public void run(int jobs, LevelJob job) {
      rounds++;
      if (pool == null) {
        for (int i = 0; i < jobs; i++) job.run(i);
        return;
      }
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < jobs; i++) {
        int s = i;
        futures.add(pool.submit(() -> job.run(s)));
      }
      Throwable error = null;
      for (Future<?> future : futures)
        try {
          future.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
          if (error == null) error = e.getCause() == null ? e : e.getCause();
        }
      if (error instanceof RuntimeException e) throw e;
      if (error != null) throw new AssertionError(error);
    }

    @Override
    public void close() {
      if (pool != null) pool.close();
    }
  }

  static RecursiveRun policy(
      Activation activation,
      boolean mult,
      int max,
      int threshold,
      RecursiveRun.StateSlot... states) {
    return new RecursiveRun(activation, mult, List.of(states), max, threshold);
  }

  List<List<String>> collect(
      Environment env, FrontierRuntime runtime, DataChunk source, Executor executor, int states) {
    List<List<String>> levels = new ArrayList<>();
    try (DataChunk output = env.chunk(VectorLayout.internalId(false))) {
      long[] mult = new long[2048];
      long[][] state = new long[states][2048];
      runtime.run(
          source,
          executor,
          () -> false,
          (level, view) -> {
            List<String> rows = new ArrayList<>();
            for (long from = 0; from < view.size(); ) {
              int count = view.fill(from, output.vector(0), mult, state);
              for (int i = 0; i < count; i++) {
                String value =
                    output.vector(0).tableIdAt(i)
                        + ":"
                        + output.vector(0).offsetAt(i)
                        + ":"
                        + mult[i];
                for (int k = 0; k < states; k++) value += ":" + state[k][i];
                rows.add(value);
              }
              from += count;
            }
            levels.add(rows);
            return true;
          });
    }
    return levels;
  }

  @Test
  void seededWalksMatchMatrixPowersAndBfsAndAreDeterministic() throws Exception {
    int n = 71;
    long[][] matrix = new long[n][n];
    var builder = graph(n);
    Random random = new Random(110);
    for (int e = 0; e < 270; e++) {
      int a = random.nextInt(n - 3), b = random.nextInt(n - 3);
      builder.edge("E", a, b, 1L);
      matrix[a][b]++;
    }
    builder.edge("E", 0, 0, 1L).edge("E", 0, 1, 1L).edge("E", 0, 1, 1L);
    matrix[0][0]++;
    matrix[0][1] += 2;
    try (InMemoryTables tables = builder.build();
        Environment env = new Environment();
        DataChunk source = env.sources(true, 1, 0)) {
      for (Activation activation : Activation.values()) {
        List<List<String>> expected = new ArrayList<>();
        long[] current = new long[n];
        current[0] = 1;
        boolean[] seen = new boolean[n];
        seen[0] = true;
        for (int level = 0; level <= 5; level++) {
          List<String> rows = new ArrayList<>();
          for (int i = 0; i < n; i++)
            if (current[i] > 0) rows.add("0:" + i + ":" + current[i] + ":1");
          if (rows.isEmpty()) break;
          expected.add(rows);
          long[] next = new long[n];
          for (int i = 0; i < n; i++)
            for (int j = 0; j < n; j++)
              if (activation == Activation.WALK || !seen[j]) next[j] += current[i] * matrix[i][j];
          for (int i = 0; i < n; i++) if (next[i] > 0) seen[i] = true;
          current = next;
        }
        for (int workers : new int[] {1, 2, 8})
          for (int threshold : new int[] {0, 12, 1000}) {
            try (Executor executor = new Executor(workers);
                FrontierRuntime runtime =
                    env.runtime(
                        tables,
                        n,
                        policy(
                            activation,
                            true,
                            5,
                            threshold,
                            new RecursiveRun.StateSlot(SlotSource.CARRY, SlotCombine.MIN, 0)),
                        workers,
                        null)) {
              for (int repeat = 0; repeat < 10; repeat++)
                assertEquals(expected, collect(env, runtime, source, executor, 1));
            }
          }
      }
    }
  }

  @Test
  void firstVisitCombinesSameLevelAndSkipsEarlierLevelsForEverySlotRule() throws Exception {
    try (InMemoryTables tables =
            graph(6)
                .edge("E", 0, 5, 7L)
                .edge("E", 0, 5, 3L)
                .edge("E", 5, 0, 100L)
                .edge("E", 5, 1, (Object) null)
                .build();
        Environment env = new Environment();
        DataChunk source = env.sources(true, 1, 0);
        Executor executor = new Executor(2)) {
      for (SlotSource kind : SlotSource.values())
        for (SlotCombine combine : SlotCombine.values()) {
          var spec = new RecursiveRun.StateSlot(kind, combine, 1);
          try (FrontierRuntime runtime =
              env.runtime(tables, 6, policy(Activation.FIRST_VISIT, true, 5, 0, spec), 2, null)) {
            long value = kind == SlotSource.CARRY ? 1 : combine == SlotCombine.MIN ? 3 : 7;
            List<List<String>> rows = collect(env, runtime, source, executor, 1);
            assertEquals(List.of("0:0:1:1"), rows.get(0));
            assertEquals(List.of("0:5:2:" + value), rows.get(1));
            assertEquals(kind == SlotSource.CARRY ? 3 : 2, rows.size());
          }
        }
    }
  }

  @Test
  void overflowIsStableAndNoLaterLevelIsReported() throws Exception {
    try (InMemoryTables tables = graph(1).edge("E", 0, 0, 1L).edge("E", 0, 0, 2L).build();
        Environment env = new Environment();
        DataChunk source = env.sources(true, 0, 0);
        Executor executor = new Executor(1);
        FrontierRuntime runtime =
            env.runtime(tables, 1, policy(Activation.WALK, true, 64, 1000), 1, null)) {
      AtomicInteger reported = new AtomicInteger();
      ArithmeticException error =
          assertThrows(
              ArithmeticException.class,
              () ->
                  runtime.run(
                      source,
                      executor,
                      () -> false,
                      (l, v) -> {
                        reported.incrementAndGet();
                        return true;
                      }));
      assertTrue(error.getMessage().contains("LBJ-graph-multiplicity-overflow"));
      assertEquals(63, reported.get());
    }
  }

  @Test
  void switchingAndRepeatedSourcesReuseNativeBuffers() throws Exception {
    int n = 1205;
    var builder = graph(n);
    for (int i = 1; i < n; i++) builder.edge("E", 0, i, (long) i).edge("E", i, 0, 1L);
    try (InMemoryTables tables = builder.build();
        Environment env = new Environment();
        DataChunk source = env.sources(true, 1, 0)) {
      List<List<String>> expected = null;
      for (int threshold : new int[] {0, 1000, 2000}) {
        try (Executor executor = new Executor(2);
            FrontierRuntime runtime =
                env.runtime(
                    tables,
                    n,
                    policy(
                        Activation.WALK,
                        true,
                        2,
                        threshold,
                        new RecursiveRun.StateSlot(SlotSource.EDGE_COLUMN, SlotCombine.MIN, 1)),
                    2,
                    null)) {
          var result = collect(env, runtime, source, executor, 1);
          if (expected == null) expected = result;
          else assertEquals(expected, result);
          assertEquals(threshold == 2000 ? 0 : 1, runtime.denseSwitches());
          long before = env.metrics.snapshot().ownersAllocated();
          // No output allocation inside this sink; all native runtime buffers have warmed.
          LevelSink sink = (l, v) -> true;
          for (int i = 0; i < 1000; i++) runtime.run(source, executor, () -> false, sink);
          if (threshold == 2000) assertEquals(before, env.metrics.snapshot().ownersAllocated());
        }
      }
    }
  }

  @Test
  void stateGatherAndSelectionMatchTimeRespectingReference() throws Exception {
    try (InMemoryTables tables =
            graph(5)
                .edge("E", 0, 1, 7L)
                .edge("E", 0, 2, 3L)
                .edge("E", 1, 3, 6L)
                .edge("E", 2, 3, 4L)
                .edge("E", 3, 4, 5L)
                .build();
        Environment env = new Environment();
        DataChunk source = env.sources(false, 1, 0);
        Executor executor = new Executor(2)) {
      EdgeStepFactory factory =
          (slot, step, chunk) ->
              batch -> {
                assertEquals(3, batch.vectorSlots());
                SelectionWriter writer = batch.selectionWriter();
                var selected = writer.beginIndexed(batch.rowCount(), batch.rowCount());
                int kept = 0;
                for (int i = 0; i < batch.rowCount(); i++)
                  if (batch.vector(1).getLong(i) >= batch.vector(2).getLong(i))
                    selected.setAtIndex(
                        io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_INT,
                        kept++,
                        i);
                writer.publishIndexed(kept);
                return batch.state().selection().selectedCount() > 0;
              };
      try (FrontierRuntime runtime =
          env.runtime(
              tables,
              5,
              policy(
                  Activation.WALK,
                  false,
                  3,
                  0,
                  new RecursiveRun.StateSlot(SlotSource.EDGE_COLUMN, SlotCombine.MIN, 1)),
              2,
              factory)) {
        assertEquals(
            List.of(
                List.of("0:0:1:1"),
                List.of("0:1:1:7", "0:2:1:3"),
                List.of("0:3:1:4"),
                List.of("0:4:1:5")),
            collect(env, runtime, source, executor, 1));
        assertTrue(runtime.edgeStepCalls() > 0);
      }
    }
  }

  @Test
  void stopDiscardsPartialLevelAndSinkCanStopNormally() throws Exception {
    var builder = graph(5000);
    for (int i = 1; i < 5000; i++) builder.edge("E", 0, i, 1L);
    try (InMemoryTables tables = builder.build();
        Environment env = new Environment();
        DataChunk source = env.sources(false, 0, 0);
        Executor executor = new Executor(2);
        FrontierRuntime runtime =
            env.runtime(
                tables,
                5000,
                policy(Activation.WALK, false, 20, 0),
                2,
                (slot, step, neighbours) -> {
                  assertEquals(2, neighbours.vectorSlots());
                  return null;
                })) {
      AtomicInteger checks = new AtomicInteger(), reported = new AtomicInteger();
      runtime.run(
          source,
          executor,
          () -> checks.incrementAndGet() > 6,
          (l, v) -> {
            reported.incrementAndGet();
            return true;
          });
      assertEquals(1, reported.get());
      assertTrue(checks.get() <= 10);
      runtime.run(source, executor, () -> false, (l, v) -> false);
      assertEquals(2, runtime.sourceRuns());
      assertEquals(2, runtime.levels());
      assertEquals(0, runtime.stateBytes());
      assertEquals(0, runtime.edgeStepCalls());
    }
  }

  @Test
  void aThrowingStepReleasesAllRuntimeBuffersOnClose() throws Exception {
    try (InMemoryTables tables = graph(2).edge("E", 0, 1, 1L).build();
        Environment env = new Environment();
        DataChunk source = env.sources(false, 0, 0);
        Executor executor = new Executor(2)) {
      long before = env.governor.outstandingBytes();
      FrontierRuntime runtime =
          env.runtime(
              tables,
              2,
              policy(Activation.WALK, false, 2, 0),
              2,
              (s, step, c) ->
                  b -> {
                    throw new IllegalStateException("step failed");
                  });
      assertThrows(
          IllegalStateException.class,
          () -> runtime.run(source, executor, () -> false, (l, v) -> true));
      runtime.close();
      runtime.close();
      assertEquals(before, env.governor.outstandingBytes());
    }
  }

  @Test
  void denialDuringConstructionReturnsToBaseline() throws Exception {
    try (InMemoryTables tables = graph(200).build();
        Environment env = new Environment(1024)) {
      assertThrows(
          RuntimeException.class,
          () -> env.runtime(tables, 200, policy(Activation.FIRST_VISIT, true, 2, 0), 1, null));
      assertEquals(0, env.governor.outstandingBytes());
    }
  }

  @Test
  void emptyAndMaximumLevelAndBothDirections() throws Exception {
    try (InMemoryTables tables =
            graph(4).edge("E", 0, 1, 1L).edge("E", 1, 2, 1L).edge("E", 2, 3, 1L).build();
        Environment env = new Environment();
        DataChunk source = env.sources(false, 0, 0);
        Executor executor = new Executor(1)) {
      try (FrontierRuntime runtime =
          env.runtime(tables, 4, policy(Activation.FIRST_VISIT, false, 2, 1000), 1, null)) {
        assertEquals(
            List.of(List.of("0:0:1"), List.of("0:1:1"), List.of("0:2:1")),
            collect(env, runtime, source, executor, 0));
      }
      source.vector(0).openWriteView(0, 1).setId(0, 0, 1);
      var topology =
          new RecursiveGraph(
              List.of(new RecursiveGraph.NodeExtent(0, 3)),
              List.of(
                  new RecursiveGraph.RelStep(
                      tables.relTable("E"),
                      List.of(RelDirection.FWD, RelDirection.BWD),
                      0,
                      0,
                      List.of(0))));
      try (FrontierRuntime runtime =
          new FrontierRuntime(
              topology,
              policy(Activation.FIRST_VISIT, false, 1, 1000),
              env.snapshot,
              env.governor,
              env.scope,
              1,
              TestVectorCapacity.rows(),
              null)) {
        assertEquals(
            List.of(List.of("0:1:1"), List.of("0:0:1", "0:2:1")),
            collect(env, runtime, source, executor, 0));
      }
      source.vector(0).openWriteView(0, 1).setId(0, 0, 3);
      try (FrontierRuntime runtime =
          env.runtime(tables, 4, policy(Activation.WALK, false, 30, 1000), 1, null)) {
        assertEquals(List.of(List.of("0:3:1")), collect(env, runtime, source, executor, 0));
        assertEquals(0, executor.rounds);
      }
    }
  }

  @Test
  void multipleTablesAndPartialFinalMorsels() throws Exception {
    int n = 1051;
    TestCatalog schema =
        new TestCatalog()
            .node("City", "id", property("id", LogicalTypeId.INT64))
            .node("State", "id", property("id", LogicalTypeId.INT64))
            .node("Country", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "CityIn",
                "City",
                "State",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY)
            .rel(
                "StateIn",
                "State",
                "Country",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY);
    Object[] ids = new Object[n];
    for (int i = 0; i < n; i++) ids[i] = (long) i;
    var builder =
        InMemoryTables.builder(schema)
            .column("City", "id", ids)
            .column("State", "id", ids)
            .column("Country", "id", 0L);
    for (int i = 0; i < n; i++) builder.edge("CityIn", 0, i).edge("StateIn", i, 0);
    try (InMemoryTables tables = builder.build();
        Environment env = new Environment();
        DataChunk source = env.sources(true, 0, 0)) {
      var topology =
          new RecursiveGraph(
              List.of(
                  new RecursiveGraph.NodeExtent(0, n - 1),
                  new RecursiveGraph.NodeExtent(1, n - 1),
                  new RecursiveGraph.NodeExtent(2, 0)),
              List.of(
                  new RecursiveGraph.RelStep(
                      tables.relTable("CityIn"), List.of(RelDirection.FWD), 0, 1, List.of(0)),
                  new RecursiveGraph.RelStep(
                      tables.relTable("StateIn"), List.of(RelDirection.FWD), 1, 2, List.of(0))));
      source.reset(2);
      source.vector(0).openWriteView(0, 2).setId(0, 0, 0);
      source.vector(0).openWriteView(0, 2).setId(1, 1, n - 1);
      source.vector(1).setLong(0, 1);
      source.vector(1).setLong(1, 1);
      List<List<String>> expected = null;
      for (int workers : new int[] {1, 2, 8})
        try (Executor executor = new Executor(workers);
            FrontierRuntime runtime =
                new FrontierRuntime(
                    topology,
                    policy(Activation.WALK, true, 2, 0),
                    env.snapshot,
                    env.governor,
                    env.scope,
                    workers,
                    TestVectorCapacity.rows(),
                    null)) {
          var result = collect(env, runtime, source, executor, 0);
          assertEquals(n + 1, result.get(1).size());
          assertEquals(List.of("2:0:" + n), result.get(2));
          if (expected == null) expected = result;
          else assertEquals(expected, result);
        }
    }
  }

  @Tag("allocation")
  @Test
  void warmedAllocationsStayWithinJobsAndBorrowedBatchShells() throws Exception {
    for (int workers : new int[] {1, 4})
      for (int threshold : new int[] {0, 2000})
        for (int edges : new int[] {10000, 100000}) {
          var builder = graph(2);
          for (int i = 0; i < edges; i++) builder.edge("E", 0, 1, 1L);
          try (InMemoryTables tables = builder.build();
              Environment env = new Environment();
              DataChunk source = env.sources(false, 0, 0);
              Executor executor = new Executor(workers);
              FrontierRuntime runtime =
                  env.runtime(
                      tables, 2, policy(Activation.WALK, false, 1, threshold), workers, null)) {
            IterationControl control = () -> false;
            LevelSink sink = (l, v) -> true;
            Runnable run = () -> runtime.run(source, executor, control, sink);
            run.run();
            long batches = runtime.neighbourBatches();
            long jobs = runtime.inlineLevels() + 2 * workers * runtime.dispatchedLevels();
            long budget = jobs * 1024 + batches * DataChunkPool.borrowShellBudgetBytes(2);
            long coordinator = AllocationBudget.bytesPerIteration(300, 30, run);
            long worker =
                AllocationBudget.assertSteadyState(
                    "frontier worker allocation",
                    budget,
                    5,
                    () -> {
                      long before = executor.workerAllocatedBytes();
                      for (int i = 0; i < 20; i++) run.run();
                      return (executor.workerAllocatedBytes() - before + 19) / 20;
                    });
            assertTrue(
                coordinator + worker <= budget,
                "coordinator=" + coordinator + " worker=" + worker + " budget=" + budget);
          }
        }
  }

  @Tag("allocation")
  @Test
  void batchAllocationDoesNotGrowWithEdgesPerBatch() throws Exception {
    for (int threshold : new int[] {0, 1000}) {
      long[] coordinator = new long[2], worker = new long[2];
      for (int full = 0; full < 2; full++) {
        int edges = full == 0 ? 1 : 2048;
        var builder = graph(2);
        for (int i = 0; i < edges; i++) builder.edge("E", 0, 1, 1L);
        try (InMemoryTables tables = builder.build();
            Environment env = new Environment();
            DataChunk source = env.sources(false, 0, 0);
            Executor executor = new Executor(2);
            FrontierRuntime runtime =
                env.runtime(tables, 2, policy(Activation.WALK, false, 1, threshold), 2, null)) {
          IterationControl control = () -> false;
          LevelSink sink = (l, v) -> true;
          Runnable run = () -> runtime.run(source, executor, control, sink);
          run.run();
          assertEquals(1, runtime.neighbourBatches());
          coordinator[full] = AllocationBudget.bytesPerIteration(20000, 100, run);
          long best = Long.MAX_VALUE;
          for (int round = 0; round < 5; round++) {
            long before = executor.workerAllocatedBytes();
            for (int i = 0; i < 100; i++) run.run();
            best = Math.min(best, (executor.workerAllocatedBytes() - before + 99) / 100);
          }
          worker[full] = best;
          long jobs = runtime.inlineLevels() + 4 * runtime.dispatchedLevels();
          long budget =
              jobs * 1024 + runtime.neighbourBatches() * DataChunkPool.borrowShellBudgetBytes(2);
          assertTrue(
              coordinator[full] + worker[full] <= budget,
              "edges="
                  + edges
                  + " coordinator="
                  + coordinator[full]
                  + " worker="
                  + worker[full]
                  + " budget="
                  + budget);
        }
      }
      assertTrue(
          coordinator[1] <= coordinator[0] + 64,
          "coordinator bytes per neighbour batch: one edge="
              + coordinator[0]
              + " full batch="
              + coordinator[1]);
      assertTrue(
          worker[1] <= worker[0] + 64,
          "worker bytes per neighbour batch: one edge=" + worker[0] + " full batch=" + worker[1]);
    }
  }

  @Test
  void sparseSearchNeverTouchesBitmapWordsRegardlessOfTableExtent() throws Exception {
    List<List<String>> expected = null;
    for (int size : new int[] {1000, 1000000}) {
      try (InMemoryTables tables = graph(size).edge("E", 0, 1, 7L).edge("E", 1, 2, 3L).build();
          Environment env = new Environment();
          DataChunk source = env.sources(false, 0, 0);
          Executor executor = new Executor(4);
          FrontierRuntime runtime =
              env.runtime(tables, size, policy(Activation.FIRST_VISIT, false, 20, 1000), 4, null)) {
        for (int run = 0; run < 3; run++) {
          var levels = collect(env, runtime, source, executor, 0);
          if (expected == null) expected = levels;
          else assertEquals(expected, levels);
          assertEquals(0, runtime.bitmapWordsTouched());
          // Nodes 0 to 2 share the first page: setup does not grow with the table.
          assertEquals(1, runtime.preparedPages());
        }
      }
    }
  }

  @Test
  void walkMultiplicityStateAboveTheAllocatorChunkSizeIsLeased() throws Exception {
    // 1,000,000 nodes need 8 * n * 3 + 2 * ceil(n / 64) * 8 = 24,250,000 per-node bytes: above
    // Arrow's 16 MiB chunk size, where the allocator stops rounding to a power of two.
    List<List<String>> expected = null;
    for (int size : new int[] {1000, 1_000_000}) {
      try (InMemoryTables tables =
              graph(size)
                  .edge("E", 0, 1, 1L)
                  .edge("E", 0, 2, 1L)
                  .edge("E", 1, 2, 1L)
                  .edge("E", 2, 0, 1L)
                  .build();
          Environment env = new Environment();
          DataChunk source = env.sources(true, 0, 0);
          Executor executor = new Executor(2);
          FrontierRuntime runtime =
              env.runtime(tables, size, policy(Activation.WALK, true, 4, 1000), 2, null)) {
        if (size == 1_000_000) {
          assertEquals(24_250_000, runtime.nodeStateBytes());
          assertTrue(env.metrics.snapshot().highWaterBytes() >= 24_250_000);
        }
        var levels = collect(env, runtime, source, executor, 0);
        assertEquals(5, levels.size());
        if (expected == null) expected = levels;
        else assertEquals(expected, levels);
      }
    }
  }

  @Test
  void denseBucketsGrowOnlyWithTheirOwnWorkerContributions() throws Exception {
    var builder = graph(10000);
    for (int i = 1; i < 10000; i++) builder.edge("E", 0, i, 1L).edge("E", i, 0, 1L);
    try (InMemoryTables tables = builder.build();
        Environment env = new Environment();
        DataChunk source = env.sources(false, 0, 0);
        Executor executor = new Executor(4);
        FrontierRuntime runtime =
            env.runtime(tables, 10000, policy(Activation.WALK, false, 2, 0), 4, null)) {
      for (int run = 0; run < 100; run++) {
        runtime.run(source, executor, () -> false, (l, v) -> true);
        for (int slot = 0; slot < 4; slot++)
          for (int p = 0; p < runtime.partitionCount(); p++) {
            assertTrue(
                runtime.bucketCapacity(slot, p) <= Math.max(64, 2 * runtime.bucketPeak(slot, p)));
            if (runtime.bucketPeak(slot, p) == 0) assertEquals(0, runtime.bucketCapacity(slot, p));
          }
      }
    }
  }

  @Test
  void nodeBufferFormulaAndOptionalFeatures() throws Exception {
    try (InMemoryTables tables = graph(65).build();
        Environment env = new Environment()) {
      for (Activation activation : Activation.values())
        for (boolean mult : new boolean[] {false, true})
          for (int count : new int[] {0, 1, 4}) {
            RecursiveRun.StateSlot[] states = new RecursiveRun.StateSlot[count];
            Arrays.fill(states, new RecursiveRun.StateSlot(SlotSource.CARRY, SlotCombine.MIN, 0));
            long before = env.governor.outstandingBytes();
            FrontierRuntime runtime =
                env.runtime(tables, 65, policy(activation, mult, 0, 3, states), 1, null);
            assertEquals(
                MemorySizes.roundedAllocationBytes(
                    65L
                            * 8
                            * (1
                                + (activation == Activation.FIRST_VISIT ? 1 : 0)
                                + (mult ? 2 : 0)
                                + 2 * count)
                        + 32),
                runtime.nodeStateBytes());
            assertEquals(65L * 16 * count, runtime.stateBytes());
            runtime.close();
            runtime.close();
            assertEquals(before, env.governor.outstandingBytes());
          }
    }
  }

  @Test
  void denialDuringOutboxGrowthCleansUp() throws Exception {
    var builder = graph(2);
    for (int i = 0; i < 100000; i++) builder.edge("E", 0, 1, 1L);
    try (InMemoryTables tables = builder.build();
        Environment env = new Environment(512 * 1024);
        DataChunk source = env.sources(false, 0, 0);
        Executor executor = new Executor(1)) {
      long before = env.governor.outstandingBytes();
      // The 512 KiB limit is sized so the runtime's batches of the default capacity fit and only
      // the outbox growth is denied.
      FrontierRuntime runtime =
          env.runtime(
              tables,
              2,
              policy(Activation.WALK, false, 1, 0),
              1,
              null,
              Limits.DEFAULT_VECTOR_CAPACITY);
      RuntimeException failure =
          assertThrows(
              RuntimeException.class,
              () -> runtime.run(source, executor, () -> false, (l, v) -> true));
      assertTrue(failure.getClass().getSimpleName().contains("Memory"), failure.toString());
      runtime.close();
      assertEquals(before, env.governor.outstandingBytes());
    }
  }

  @Test
  void oneThousandDifferentSourcesEqualFreshRuntimes() throws Exception {
    int n = 1001;
    var builder = graph(n);
    for (int i = 0; i < n; i++) builder.edge("E", i, (i + 1) % n, 1L);
    try (InMemoryTables tables = builder.build();
        Environment env = new Environment();
        DataChunk source = env.sources(true, 0, 0);
        DataChunk out = env.chunk(VectorLayout.internalId(false));
        Executor executor = new Executor(1);
        FrontierRuntime runtime =
            env.runtime(tables, n, policy(Activation.WALK, true, 2, 1000), 1, null)) {
      long[] multiplicity = new long[2048];
      long[][] reached = new long[3][2];
      LevelSink sink =
          (l, v) -> {
            assertEquals(1, v.fill(0, out.vector(0), multiplicity));
            reached[l][0] = out.vector(0).offsetAt(0);
            reached[l][1] = multiplicity[0];
            return true;
          };
      runtime.run(source, executor, () -> false, sink);
      for (int i = 1; i <= 1000; i++) {
        source.vector(0).openWriteView(0, 1).setId(0, 0, i);
        long allocations = env.metrics.snapshot().ownersAllocated();
        long bytes = env.governor.outstandingBytes();
        runtime.run(source, executor, () -> false, sink);
        assertEquals(allocations, env.metrics.snapshot().ownersAllocated());
        assertEquals(bytes, env.governor.outstandingBytes());
        try (FrontierRuntime fresh =
            env.runtime(tables, n, policy(Activation.WALK, true, 2, 1000), 1, null)) {
          List<List<String>> expected = collect(env, fresh, source, executor, 0);
          for (int l = 0; l < 3; l++)
            assertEquals(List.of("0:" + reached[l][0] + ":" + reached[l][1]), expected.get(l));
        }
      }
    }
  }

  @Test
  void stateViewsAreBorrowedReadOnlyAndExpireWithTheLevel() throws Exception {
    try (InMemoryTables tables = graph(2).edge("E", 0, 1, 7L).build();
        Environment env = new Environment();
        DataChunk source = env.sources(false, 1, 0);
        Executor executor = new Executor(1);
        FrontierRuntime runtime =
            env.runtime(
                tables,
                2,
                policy(
                    Activation.FIRST_VISIT,
                    false,
                    1,
                    1000,
                    new RecursiveRun.StateSlot(SlotSource.CARRY, SlotCombine.MIN, 0)),
                1,
                null)) {
      java.util.concurrent.atomic.AtomicReference<FrontierView> saved =
          new java.util.concurrent.atomic.AtomicReference<>();
      runtime.run(
          source,
          executor,
          () -> false,
          (level, view) -> {
            saved.set(view);
            var state = view.state(0).getFirst();
            assertTrue(state.isReadOnly());
            assertEquals(
                1,
                state.getAtIndex(
                    io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG,
                    level));
            return true;
          });
      assertThrows(IllegalStateException.class, () -> saved.get().state(0));
    }
  }
}
