package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scenario "One result set per worker and pipeline" of {@code processor/pipeline-runtime}: each
 * worker creates its result set, chunks, and vectors once before its first batch, reuses them for
 * every batch, and closes them exactly once when it ends. Warm-up may add only the lazily sized
 * buffers of each chunk state's two selection scratches; nothing is allocated after that.
 */
@Timeout(60)
class ResultSetPerWorkerTest {

  private static final int THREADS = 4;
  private static final int BATCHES = 400;

  @Test
  void eachWorkerAllocatesItsResultSetOnceAndClosesItOnce() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, BATCHES, 64, SelectionForm.INDEXED, 8, 1, 20_000, null);
    Probe probe = new Probe(1, source);
    TestPlans.CountingSink sink = new TestPlans.CountingSink(2, probe, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1, 1), source, probe, sink);

    MemoryMetrics.Snapshot before = governor.metrics().snapshot();
    try (TaskScheduler scheduler = TaskScheduler.create(THREADS);
        MemoryScope scope = MemoryScope.create("result-set-per-worker", ScopeRole.QUERY)) {
      ExecutionContext context =
          TestPlans.context(governor, scope, ExecutionOptions.withThreads(THREADS));
      context.start(plan);
      try {
        for (Pipeline pipeline : plan.pipelines()) {
          new Task(plan, pipeline, context).run(scheduler);
        }
      } finally {
        for (OperatorSharedState state : context.sharedStates()) {
          if (state != null) {
            state.close();
          }
        }
      }
      assertNull(context.firstError(), "the run failed");
    }
    MemoryMetrics.Snapshot after = governor.metrics().snapshot();

    assertEquals(THREADS, probe.workers.size(), "every worker started");
    long batches = 0;
    long ownersAtEnd = 0;
    for (Worker worker : probe.workers.values()) {
      assertEquals(List.of(), worker.changes, "worker " + worker.index + " replaced its state");
      for (DataChunk chunk : worker.chunks) {
        assertTrue(chunk.isClosed(), "worker " + worker.index + " left a chunk open");
      }
      batches += worker.batches;
      ownersAtEnd += worker.owners;
    }
    assertEquals(BATCHES, batches);
    long allocated = after.ownersAllocated() - before.ownersAllocated();
    assertEquals(ownersAtEnd, allocated, "owners allocated outside the workers' result sets");
    assertEquals(allocated, after.ownersReleased() - before.ownersReleased(), "owners released");
    assertEquals(before.ownersOutstanding(), after.ownersOutstanding());
  }

  /** What one worker held when its probe started, and every change seen at a later batch. */
  private static final class Worker {
    final int index;
    final ResultSet resultSet;
    final List<DataChunk> chunks;
    final List<ValueVector> vectors = new ArrayList<>();
    final int ownersAtStart;
    final List<String> changes = new ArrayList<>();
    int owners;
    long batches;

    Worker(WorkerContext context) {
      this.index = context.workerIndex();
      this.resultSet = context.resultSet();
      this.chunks = List.copyOf(context.chunks());
      for (DataChunk chunk : chunks) {
        vectors.addAll(chunk.vectors());
      }
      this.ownersAtStart = context.scope().registeredOwners();
      this.owners = ownersAtStart;
    }

    void observe(WorkerContext context) {
      batches++;
      if (context.resultSet() != resultSet) {
        changes.add("result set at batch " + batches);
      }
      if (!context.chunks().equals(chunks)) {
        changes.add("chunks at batch " + batches);
      }
      List<ValueVector> current = new ArrayList<>();
      for (DataChunk chunk : context.chunks()) {
        current.addAll(chunk.vectors());
      }
      if (!current.equals(vectors)) {
        changes.add("vectors at batch " + batches);
      }
      // Warm-up: each chunk state sizes its two selection scratch buffers once, on first use.
      int registered = context.scope().registeredOwners();
      int warmUpLimit = ownersAtStart + 2 * chunks.size();
      if (registered < owners || registered > warmUpLimit) {
        changes.add(
            "owners "
                + owners
                + " -> "
                + registered
                + " at batch "
                + batches
                + " (warm-up limit "
                + warmUpLimit
                + ")");
      }
      owners = registered;
    }
  }

  /** A pass-through operator that records its worker's state at start and at every batch. */
  private static final class Probe implements PhysicalOperator {
    final int id;
    final PhysicalOperator child;
    final Map<Integer, Worker> workers = new ConcurrentHashMap<>();

    Probe(int id, PhysicalOperator child) {
      this.id = id;
      this.child = child;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.FILTER;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of(child);
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext context, OperatorLocalState input) {
      Worker observed = new Worker(context);
      workers.put(observed.index, observed);
      return new StreamingState(id, context) {
        @Override
        public boolean next() {
          if (!input.getNextTuple()) {
            return false;
          }
          observed.observe(context);
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "result-set probe";
    }
  }
}
