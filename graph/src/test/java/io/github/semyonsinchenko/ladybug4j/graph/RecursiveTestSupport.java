package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectorCapacity;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Shared in-memory fixtures for the parent-recording and path-enumeration tests. */
final class RecursiveTestSupport {
  private RecursiveTestSupport() {}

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

  /** One recursive relationship table projected with target ID and {@code _ID}. */
  static RecursiveGraph topology(InMemoryTables tables, int nodes) {
    return new RecursiveGraph(
        List.of(new RecursiveGraph.NodeExtent(0, nodes - 1)),
        List.of(
            new RecursiveGraph.RelStep(
                tables.relTable("E"), List.of(RelDirection.FWD), 0, 0, List.of(0, 1))));
  }

  static RecursiveRun policy(
      Activation activation,
      boolean trackMultiplicity,
      boolean recordParents,
      int maxLevel,
      int threshold,
      RecursiveRun.StateSlot... states) {
    return new RecursiveRun(
        activation, trackMultiplicity, recordParents, List.of(states), maxLevel, threshold);
  }

  static final class Env implements AutoCloseable {
    final MemoryMetrics metrics = new MemoryMetrics();
    final MemoryGovernor governor;
    final MemoryScope scope = MemoryScope.create("test", ScopeRole.QUERY);
    final PageFile file;
    final ReadSnapshot snapshot;

    Env(Path directory) throws Exception {
      this(directory, 1L << 30);
    }

    Env(Path directory, long limit) throws Exception {
      governor = new MemoryGovernor(limit, metrics);
      Path path = Files.createTempFile(directory, "empty-", ".db");
      Files.write(path, new byte[NativeFormat.PAGE_SIZE]);
      Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis() - 3_600_000));
      file = PageFile.open(path);
      snapshot = file.acquireReadSnapshot();
    }

    DataChunk chunk(int capacity, VectorLayout... layouts) {
      DataChunk chunk = DataChunk.create(capacity, governor, scope);
      for (int i = 0; i < layouts.length; i++)
        chunk.setVector(
            i, ValueVector.allocate(layouts[i], capacity, chunk.state(), governor, scope));
      return chunk;
    }

    DataChunk sources(boolean mult, int state, long offset) {
      VectorLayout[] layouts = new VectorLayout[1 + (mult ? 1 : 0) + state];
      layouts[0] = VectorLayout.internalId(false);
      Arrays.fill(layouts, 1, layouts.length, VectorLayout.fixedWidth(8, false));
      DataChunk source = chunk(2048, layouts);
      source.reset(1);
      source.vector(0).openWriteView(0, 1).setId(0, 0, offset);
      for (int i = 1; i < layouts.length; i++) source.vector(i).setLong(0, 1);
      return source;
    }

    FrontierRuntime runtime(
        RecursiveGraph topology, RecursiveRun policy, int workers, EdgeStepFactory factory) {
      return new FrontierRuntime(
          topology, policy, snapshot, governor, scope, workers, TestVectorCapacity.rows(), factory);
    }

    @Override
    public void close() {
      scope.close();
      file.close();
      if (governor.outstandingBytes() != 0)
        throw new AssertionError("outstanding bytes " + governor.outstandingBytes());
      governor.close();
    }
  }

  static final class Executor implements LevelExecutor, AutoCloseable {
    final int slots;
    final ExecutorService pool;
    final List<Thread> threads = new java.util.concurrent.CopyOnWriteArrayList<>();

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
      pool.close();
    }
  }

  static List<long[]> enumerate(
      Env env,
      FrontierRuntime runtime,
      int lowerBound,
      PathSemantic semantic,
      SemiMask[] pathNodeMask,
      SemiMask[] outputNodeMask,
      long limit,
      int batchCapacity) {
    List<long[]> paths = new ArrayList<>();
    try (DataChunk output =
        env.chunk(
            batchCapacity, VectorLayout.internalId(false), VectorLayout.fixedWidth(8, false))) {
      PathEnumerator enumerator = runtime.pathEnumerator();
      enumerator.reset(lowerBound, semantic, pathNodeMask, outputNodeMask, limit);
      int count;
      while ((count = enumerator.fill(output.vector(0), output.vector(1), () -> false)) > 0) {
        for (int i = 0; i < count; i++)
          paths.add(
              new long[] {
                output.vector(0).tableIdAt(i),
                output.vector(0).offsetAt(i),
                output.vector(1).getLong(i)
              });
      }
    }
    return paths;
  }

  /** Every record currently reachable from a node head, flattened for multiset comparison. */
  static List<long[]> records(FrontierRuntime runtime) {
    List<long[]> records = new ArrayList<>();
    for (int table = 0; table < runtime.nodeTableCount(); table++)
      for (long offset = 0; offset < runtime.nodeSize(table); offset++) {
        long record = runtime.nodeHead(table, offset);
        while (record != -1) {
          records.add(
              new long[] {
                runtime.recordLevel(record),
                runtime.recordParentTable(record),
                runtime.recordParentOffset(record),
                runtime.recordEdgeRelTable(record),
                runtime.recordEdgeOffset(record)
              });
          record = runtime.recordNext(record);
        }
      }
    return records;
  }

  static final Comparator<long[]> RECORD_ORDER =
      (a, b) -> {
        for (int i = 0; i < a.length; i++) {
          int compared = Long.compare(a[i], b[i]);
          if (compared != 0) return compared;
        }
        return 0;
      };

  static List<long[]> sorted(List<long[]> values) {
    List<long[]> copy = new ArrayList<>(values);
    copy.sort(RECORD_ORDER);
    return copy;
  }

  static void assertRecordsEqual(List<long[]> expected, List<long[]> actual) {
    List<long[]> left = sorted(expected), right = sorted(actual);
    if (left.size() != right.size())
      throw new AssertionError("record count " + left.size() + " != " + right.size());
    for (int i = 0; i < left.size(); i++)
      if (Arrays.compare(left.get(i), right.get(i)) != 0)
        throw new AssertionError(
            "record "
                + i
                + ": "
                + Arrays.toString(left.get(i))
                + " != "
                + Arrays.toString(right.get(i)));
  }
}
