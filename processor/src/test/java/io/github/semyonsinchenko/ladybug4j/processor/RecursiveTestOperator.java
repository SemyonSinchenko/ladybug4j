package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.graph.EdgeStep;
import io.github.semyonsinchenko.ladybug4j.graph.FrontierRuntime;
import io.github.semyonsinchenko.ladybug4j.graph.LevelExecutor;
import io.github.semyonsinchenko.ladybug4j.graph.LevelJob;
import io.github.semyonsinchenko.ladybug4j.graph.RecursiveGraph;
import io.github.semyonsinchenko.ladybug4j.graph.RecursiveRun;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.LevelRunner;
import io.github.semyonsinchenko.ladybug4j.processor.scan.PredicateEdgeStep;
import java.util.List;
import java.util.function.IntConsumer;

/** Test-only recursive sink and primitive result source, using the production graph runtime. */
final class RecursiveTestOperator implements IterativeSink {
  final RecursiveGraph graph;
  final RecursiveRun policy;
  final long[] sources;
  final long limit;
  final ExpressionDescription predicate;
  final IntConsumer afterSource;
  final Runnable beforeBatch;
  final java.util.List<Thread> levelThreads =
      java.util.Collections.synchronizedList(new java.util.ArrayList<>());

  RecursiveTestOperator(
      RecursiveGraph graph,
      RecursiveRun policy,
      long[] sources,
      long limit,
      ExpressionDescription predicate,
      IntConsumer afterSource,
      Runnable beforeBatch) {
    this.graph = graph;
    this.policy = policy;
    this.sources = sources;
    this.limit = limit;
    this.predicate = predicate;
    this.afterSource = afterSource;
    this.beforeBatch = beforeBatch;
  }

  final java.util.List<Thread> jobThreads =
      java.util.Collections.synchronizedList(new java.util.ArrayList<>());
  final java.util.List<Thread> batchThreads =
      java.util.Collections.synchronizedList(new java.util.ArrayList<>());
  final java.util.List<Integer> reportedLevels = new java.util.ArrayList<>();
  final java.util.List<Long> frontierCounts = new java.util.ArrayList<>();
  boolean capture = true;

  @Override
  public int id() {
    return 0;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.TABLE_FUNCTION_CALL;
  }

  @Override
  public String describe() {
    return "test recursive extend";
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new Rows(context);
  }

  @Override
  public void iterate(LevelRunner runner) {
    Rows rows = (Rows) runner.execution().sharedState(id());
    levelThreads.clear();
    jobThreads.clear();
    batchThreads.clear();
    reportedLevels.clear();
    frontierCounts.clear();
    LevelExecutor executor =
        !capture
            ? runner
            : new LevelExecutor() {
              @Override
              public int slots() {
                return runner.slots();
              }

              @Override
              public void run(int jobs, LevelJob job) {
                runner.run(
                    jobs,
                    slot -> {
                      jobThreads.add(Thread.currentThread());
                      job.run(slot);
                    });
              }
            };
    WorkerContext coordinator = runner.worker(0);
    rows.runtime =
        new FrontierRuntime(
            graph,
            policy,
            coordinator.snapshot(),
            coordinator.governor(),
            runner.execution().queryScope(),
            runner.slots(),
            runner.execution().vectorCapacity(),
            (slot, stepIndex, chunk) -> {
              EdgeStep actual = null;
              if (predicate != null) {
                PredicateEdgeStep step =
                    new PredicateEdgeStep(predicate, chunk, runner.worker(slot));
                runner.own(slot, step);
                actual = step;
              }
              EdgeStep selected = actual;
              if (beforeBatch == null && !capture) return selected;
              return batch -> {
                if (capture) batchThreads.add(Thread.currentThread());
                if (beforeBatch != null) beforeBatch.run();
                return selected == null || selected.refine(batch);
              };
            });
    try (DataChunk source =
            chunk(coordinator, VectorLayout.internalId(false), VectorLayout.fixedWidth(8, false));
        DataChunk output = chunk(coordinator, VectorLayout.internalId(false))) {
      long nodeCount = 0;
      for (var node : graph.nodes())
        nodeCount = Math.addExact(nodeCount, Math.addExact(node.maxOffset(), 1));
      long[] multiplicities = new long[(int) Math.min(output.capacity(), nodeCount)];
      for (int sourceIndex = 0; sourceIndex < sources.length; sourceIndex++) {
        if (runner.control().stopRequested()) break;
        long sourceId = sources[sourceIndex];
        source.reset(1);
        source.vector(0).openWriteView(0, 1).setId(0, graph.nodes().getFirst().tableId(), sourceId);
        source.vector(1).setLong(0, 1);
        rows.runtime.run(
            source,
            executor,
            runner.control(),
            (level, view) -> {
              if (capture) {
                levelThreads.add(Thread.currentThread());
                reportedLevels.add(level);
                frontierCounts.add(view.size());
              }
              runner.level(level, view);
              for (long from = 0; from < view.size(); ) {
                int count = view.fill(from, output.vector(0), multiplicities, null);
                for (int i = 0; i < count; i++) {
                  if (rows.size == limit) break;
                  rows.append(sourceId, output.vector(0).offsetAt(i), level, multiplicities[i]);
                }
                from += count;
                if (rows.size == limit) {
                  if (coordinator.completeAt(0))
                    coordinator.profile().add(QueryProfile.Metric.EARLY_COMPLETIONS, id(), 1);
                  return false;
                }
              }
              return true;
            });
        if (afterSource != null) afterSource.accept(sourceIndex);
      }
    } finally {
      runner.record(rows.runtime);
    }
  }

  private static DataChunk chunk(WorkerContext worker, VectorLayout... layouts) {
    int capacity = worker.execution().vectorCapacity();
    DataChunk chunk = DataChunk.create(capacity, worker.governor(), worker.scope());
    for (int i = 0; i < layouts.length; i++)
      chunk.setVector(
          i,
          ValueVector.allocate(
              layouts[i], capacity, chunk.state(), worker.governor(), worker.scope()));
    return chunk;
  }

  static final class Rows implements OperatorSharedState {
    final ExecutionContext context;
    ScratchBuffers.Allocation allocation;
    java.lang.foreign.MemorySegment data;
    int capacity, size;
    int finalizes;
    FrontierRuntime runtime;

    Rows(ExecutionContext context) {
      this.context = context;
    }

    void append(long source, long target, long level, long multiplicity) {
      if (size == capacity) {
        int next = capacity == 0 ? 64 : Math.multiplyExact(capacity, 2);
        var grown =
            ScratchBuffers.allocate(
                Math.multiplyExact((long) next, 32), context.governor(), context.queryScope());
        if (size > 0)
          java.lang.foreign.MemorySegment.copy(data, 0, grown.segment(), 0, (long) size * 32);
        release();
        allocation = grown;
        data = grown.segment();
        capacity = next;
      }
      long base = (long) size++ * 4;
      data.setAtIndex(LE_LONG, base, source);
      data.setAtIndex(LE_LONG, base + 1, target);
      data.setAtIndex(LE_LONG, base + 2, level);
      data.setAtIndex(LE_LONG, base + 3, multiplicity);
    }

    void release() {
      if (allocation != null) {
        allocation.lease().close();
        allocation.owner().close();
        allocation = null;
      }
    }

    @Override
    public void finalizeState() {
      finalizes++;
    }

    @Override
    public void close() {
      if (runtime != null) runtime.close();
      release();
    }
  }

  static final class Scan implements PhysicalOperator {
    final RecursiveTestOperator input;

    Scan(RecursiveTestOperator input) {
      this.input = input;
    }

    @Override
    public int id() {
      return 1;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.SCAN_NODE_TABLE;
    }

    @Override
    public boolean isSource() {
      return true;
    }

    @Override
    public int maxParallelism(ExecutionOptions options) {
      return 1;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of(input);
    }

    @Override
    public String describe() {
      return "recursive results";
    }

    @Override
    public int[] sharedStateReads() {
      return new int[] {input.id()};
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      Rows rows = (Rows) worker.execution().sharedState(input.id());
      if (rows.finalizes != 1)
        throw new IllegalStateException("recursive results not finalized exactly once");
      DataChunk out = worker.chunk(0);
      for (int i = 0; i < 4; i++)
        out.setVector(
            i,
            ValueVector.allocate(
                VectorLayout.fixedWidth(8, false),
                out.capacity(),
                out.state(),
                worker.governor(),
                worker.scope()));
      return new OperatorLocalState() {
        int offset;

        @Override
        public boolean getNextTuple() {
          worker.checkCancelled(id());
          if (offset == rows.size) return false;
          int count = Math.min(out.capacity(), rows.size - offset);
          out.reset(count);
          for (int c = 0; c < 4; c++) {
            var data = out.vector(c).dataSnapshot();
            for (int i = 0; i < count; i++)
              data.setAtIndex(
                  LE_LONG, i, rows.data.getAtIndex(LE_LONG, (long) (offset + i) * 4 + c));
          }
          offset += count;
          return true;
        }

        @Override
        public void close() {}
      };
    }
  }
}
