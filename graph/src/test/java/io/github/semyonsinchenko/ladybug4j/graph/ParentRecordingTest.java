package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.assertRecordsEqual;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.enumerate;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.graph;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.policy;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.records;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.topology;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParentRecordingTest {
  @TempDir java.nio.file.Path directory;

  private static List<long[]> nodeRecords(FrontierRuntime runtime, int table, long offset) {
    List<long[]> result = new ArrayList<>();
    long record = runtime.nodeHead(table, offset);
    while (record != -1) {
      result.add(
          new long[] {
            runtime.recordLevel(record),
            runtime.recordParentTable(record),
            runtime.recordParentOffset(record),
            runtime.recordEdgeRelTable(record),
            runtime.recordEdgeOffset(record)
          });
      record = runtime.recordNext(record);
    }
    return result;
  }

  @Test
  void parentsOfADiamond() throws Exception {
    try (InMemoryTables tables =
            graph(4)
                .edge("E", 0, 1, 1L)
                .edge("E", 0, 2, 1L)
                .edge("E", 1, 3, 1L)
                .edge("E", 2, 3, 1L)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1)) {
      RecursiveGraph topology = topology(tables, 4);
      try (FrontierRuntime runtime =
          env.runtime(topology, policy(Activation.WALK, false, true, 3, 1000), 1, null)) {
        runtime.run(source, executor, () -> false, (level, view) -> true);
        List<long[]> one = nodeRecords(runtime, 0, 1);
        List<long[]> two = nodeRecords(runtime, 0, 2);
        assertEquals(1, one.size());
        assertEquals(1, two.size());
        assertEquals(1, one.getFirst()[0]);
        assertEquals(0, one.getFirst()[1]);
        assertEquals(0, one.getFirst()[2]);
        assertEquals(0, one.getFirst()[4]);
        assertEquals(1, two.getFirst()[0]);
        assertEquals(0, two.getFirst()[2]);
        assertEquals(1, two.getFirst()[4]);
        List<long[]> three = nodeRecords(runtime, 0, 3);
        assertEquals(2, three.size());
        assertEquals(2, three.getFirst()[0]);
        assertEquals(2, three.getLast()[0]);
        Set<Long> parents = new HashSet<>();
        Set<Long> edges = new HashSet<>();
        for (long[] record : three) {
          parents.add(record[2]);
          edges.add(record[4]);
        }
        assertEquals(Set.of(1L, 2L), parents);
        assertEquals(Set.of(2L, 3L), edges);
      }
    }
  }

  /**
   * "First-visit parents" (change 152): under first-visit activation node 3 keeps both level-2
   * records, and node 1, which the edge {@code 3 -> 1} reaches again at level 3, only its level-1
   * record.
   */
  @Test
  void firstVisitRecordsOnlyTheShortestLevel() throws Exception {
    try (InMemoryTables tables =
            graph(4)
                .edge("E", 0, 1, 1L)
                .edge("E", 0, 2, 1L)
                .edge("E", 1, 3, 1L)
                .edge("E", 2, 3, 1L)
                .edge("E", 3, 1, 1L)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1)) {
      try (FrontierRuntime runtime =
          env.runtime(
              topology(tables, 4), policy(Activation.FIRST_VISIT, false, true, 4, 1000), 1, null)) {
        runtime.run(source, executor, () -> false, (level, view) -> true);
        List<long[]> one = nodeRecords(runtime, 0, 1);
        assertEquals(1, one.size());
        assertEquals(1, one.getFirst()[0]);
        List<long[]> three = nodeRecords(runtime, 0, 3);
        assertEquals(2, three.size());
        for (long[] record : three) assertEquals(2, record[0]);
        assertEquals(0, nodeRecords(runtime, 0, 0).size(), "the source is never reached again");
      }
    }
  }

  @Test
  void recordsAreListedByDescendingLevel() throws Exception {
    try (InMemoryTables tables =
            graph(3).edge("E", 0, 1, 1L).edge("E", 1, 0, 1L).edge("E", 0, 2, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1)) {
      try (FrontierRuntime runtime =
          env.runtime(
              topology(tables, 3), policy(Activation.WALK, false, true, 3, 1000), 1, null)) {
        runtime.run(source, executor, () -> false, (level, view) -> true);
        int previous = Integer.MAX_VALUE;
        for (long[] record : nodeRecords(runtime, 0, 0)) {
          assertTrue(record[0] <= previous);
          previous = (int) record[0];
        }
      }
    }
  }

  @Test
  void workerCountsProduceEqualRecordMultisets() throws Exception {
    int n = 17;
    var builder = graph(n);
    Random random = new Random(111);
    for (int e = 0; e < 90; e++) {
      int from = random.nextInt(n), to = random.nextInt(n);
      builder.edge("E", from, to, 1L);
      if (e % 5 == 0) builder.edge("E", from, to, 1L);
    }
    List<long[]> expected = null;
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0)) {
      for (int threshold : new int[] {0, 1000}) {
        expected = null;
        for (int workers : new int[] {1, 2, 8})
          try (RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(workers);
              FrontierRuntime runtime =
                  env.runtime(
                      topology(tables, n),
                      policy(Activation.WALK, false, true, 4, threshold),
                      workers,
                      null)) {
            runtime.run(source, executor, () -> false, (level, view) -> true);
            List<long[]> actual = records(runtime);
            if (expected == null) expected = actual;
            else assertRecordsEqual(expected, actual);
          }
      }
    }
  }

  @Test
  void parentRecordCountIsIdenticalForEveryWorkerCount() throws Exception {
    int n = 17;
    var builder = graph(n);
    Random random = new Random(112);
    for (int e = 0; e < 90; e++) {
      int from = random.nextInt(n), to = random.nextInt(n);
      builder.edge("E", from, to, 1L);
      if (e % 5 == 0) builder.edge("E", from, to, 1L);
    }
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0)) {
      for (int threshold : new int[] {0, 1000}) {
        Long expected = null;
        for (int workers : new int[] {1, 2, 8})
          try (RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(workers);
              FrontierRuntime runtime =
                  env.runtime(
                      topology(tables, n),
                      policy(Activation.WALK, false, true, 4, threshold),
                      workers,
                      null)) {
            runtime.run(source, executor, () -> false, (level, view) -> true);
            long count = runtime.parentRecords();
            assertEquals(records(runtime).size(), count, "the counter agrees with the lists");
            if (expected == null) expected = count;
            else assertEquals(expected, count, "workers=" + workers + " threshold=" + threshold);
          }
      }
    }
  }

  @Test
  void parentBuffersAreReusedAcrossAThousandRuns() throws Exception {
    try (InMemoryTables tables =
            graph(5)
                .edge("E", 0, 1, 1L)
                .edge("E", 0, 2, 1L)
                .edge("E", 1, 3, 1L)
                .edge("E", 2, 3, 1L)
                .edge("E", 3, 4, 1L)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1)) {
      RecursiveRun policy = policy(Activation.WALK, false, true, 4, 1000);
      try (FrontierRuntime runtime = env.runtime(topology(tables, 5), policy, 1, null)) {
        List<long[]> expected = null;
        for (int run = 0; run < 1000; run++) {
          runtime.run(source, executor, () -> false, (level, view) -> true);
          List<long[]> paths =
              enumerate(env, runtime, 1, PathSemantic.WALK, null, null, 1L << 40, 2048);
          if (expected == null) expected = paths;
          else assertRecordsEqual(expected, paths);
        }
      }
    }
  }

  @Test
  void noNativeAllocationAfterTheFirstRunAndBatchOfTheIteration() throws Exception {
    try (InMemoryTables tables =
            graph(6)
                .edge("E", 0, 1, 1L)
                .edge("E", 0, 2, 1L)
                .edge("E", 1, 3, 1L)
                .edge("E", 2, 3, 1L)
                .edge("E", 3, 4, 1L)
                .edge("E", 4, 5, 1L)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1)) {
      try (FrontierRuntime runtime =
          env.runtime(
              topology(tables, 6), policy(Activation.WALK, false, true, 5, 1000), 1, null)) {
        try (DataChunk output =
            env.chunk(2048, VectorLayout.internalId(false), VectorLayout.fixedWidth(8, false))) {
          PathEnumerator enumerator = runtime.pathEnumerator();
          Runnable iteration =
              () -> {
                runtime.run(source, executor, () -> false, (level, view) -> true);
                enumerator.reset(1, PathSemantic.WALK, null, null, 1L << 40);
                while (enumerator.fill(output.vector(0), output.vector(1), () -> false) > 0) {}
              };
          iteration.run();
          long owners = env.metrics.snapshot().ownersAllocated();
          long bytes = env.governor.outstandingBytes();
          for (int i = 0; i < 1000; i++) iteration.run();
          assertEquals(owners, env.metrics.snapshot().ownersAllocated());
          assertEquals(bytes, env.governor.outstandingBytes());
        }
      }
    }
  }

  @Tag("allocation")
  @Test
  void recordingAllocatesAtMostAConstantPerRun() throws Exception {
    try (InMemoryTables tables =
            graph(6)
                .edge("E", 0, 1, 1L)
                .edge("E", 0, 2, 1L)
                .edge("E", 1, 3, 1L)
                .edge("E", 2, 3, 1L)
                .edge("E", 3, 4, 1L)
                .edge("E", 4, 5, 1L)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(2)) {
      try (FrontierRuntime runtime =
          env.runtime(topology(tables, 6), policy(Activation.WALK, false, true, 5, 0), 2, null)) {
        Runnable run = () -> runtime.run(source, executor, () -> false, (level, view) -> true);
        run.run();
        long jobs = runtime.inlineLevels() + 2L * 2 * runtime.dispatchedLevels();
        long budget = 1024 * (jobs + runtime.levels()) + 4096;
        long perRun = AllocationBudget.bytesPerIteration(200, 50, run);
        assertTrue(
            perRun <= budget, "recording allocated " + perRun + " bytes per run; budget " + budget);
      }
    }
  }

  @Test
  void recordParentsRequiresStepColumnOne() throws Exception {
    try (InMemoryTables tables = graph(2).edge("E", 0, 1, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      RecursiveGraph withoutEdgeId =
          new RecursiveGraph(
              List.of(new RecursiveGraph.NodeExtent(0, 1)),
              List.of(
                  new RecursiveGraph.RelStep(
                      tables.relTable("E"), List.of(RelDirection.FWD), 0, 0, List.of(0))));
      IllegalArgumentException error =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  env.runtime(
                      withoutEdgeId, policy(Activation.WALK, false, true, 2, 1000), 1, null));
      assertTrue(error.getMessage().contains("column 1"));
      assertEquals(0, env.governor.outstandingBytes());
    }
  }

  @Test
  void parentBufferGrowthKeepsRecordIndexesValid() throws Exception {
    int edges = 200;
    var builder = graph(2);
    for (int edge = 0; edge < edges; edge++) builder.edge("E", 0, 1, (long) edge);
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1)) {
      try (FrontierRuntime runtime =
          env.runtime(
              topology(tables, 2), policy(Activation.WALK, false, true, 1, 1000), 1, null)) {
        runtime.run(source, executor, () -> false, (level, view) -> true);
        List<long[]> records = nodeRecords(runtime, 0, 1);
        assertEquals(edges, records.size());
        Set<Long> edgeOffsets = new HashSet<>();
        for (long[] record : records) {
          assertEquals(1, record[0]);
          assertEquals(0, record[1]);
          assertEquals(0, record[2]);
          edgeOffsets.add(record[4]);
        }
        assertEquals(edges, edgeOffsets.size());
        for (long edge = 0; edge < edges; edge++)
          assertTrue(edgeOffsets.contains(edge), "missing edge " + edge);
      }
    }
  }

  @Tag("allocation")
  @Test
  void manyParentRecordsKeepAllocationAtTheJobConstant() throws Exception {
    int edges = 5000;
    var builder = graph(2);
    for (int edge = 0; edge < edges; edge++) builder.edge("E", 0, 1, (long) edge);
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1)) {
      try (FrontierRuntime runtime =
          env.runtime(topology(tables, 2), policy(Activation.WALK, false, true, 1, 0), 1, null)) {
        Runnable run = () -> runtime.run(source, executor, () -> false, (level, view) -> true);
        run.run();
        assertEquals(edges, runtime.parentRecordCount(0));
        long jobs = runtime.inlineLevels() + 2L * runtime.dispatchedLevels();
        long budget = 1024 * (jobs + runtime.levels()) + 4096;
        long perRun = AllocationBudget.bytesPerIteration(200, 50, run);
        assertTrue(
            perRun <= budget,
            edges + " records allocated " + perRun + " bytes per run; budget " + budget);
      }
    }
  }
}
