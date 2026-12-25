package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The worker-local morsel count an operator above a source reads. */
class MorselCountTest {

  @Test
  void theCountChangesOnEachMorselsFirstBatch() {
    List<Long> counts = Collections.synchronizedList(new ArrayList<>());
    MorselSource source = new MorselSource(0, 6, 2);
    Recorder recorder = new Recorder(1, source, counts);
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(2, recorder, new int[] {0}, false, new TestPlans.Events());
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, recorder, sink);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("morsel-count", ScopeRole.QUERY)) {
      ExecutionContext context =
          TestPlans.context(governor, scope, ExecutionOptions.withThreads(1));
      context.start(plan, null);
      try {
        new Task(plan, plan.pipelines().getFirst(), context).run(scheduler);
      } finally {
        for (OperatorSharedState state : context.sharedStates()) {
          if (state != null) {
            state.close();
          }
        }
      }
    }
    assertEquals(List.of(1L, 1L, 2L, 2L, 3L, 3L), counts);
  }

  /** Emits a batch and claims a morsel every {@code batchesPerMorsel} batches. */
  private static final class MorselSource implements PhysicalOperator {
    private final int id;
    private final int batches;
    private final int batchesPerMorsel;

    MorselSource(int id, int batches, int batchesPerMorsel) {
      this.id = id;
      this.batches = batches;
      this.batchesPerMorsel = batchesPerMorsel;
    }

    @Override
    public int id() {
      return id;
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
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      DataChunk chunk = worker.chunk(0);
      ValueVector values =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, true),
              chunk.capacity(),
              chunk.state(),
              worker.governor(),
              worker.scope());
      chunk.setVector(0, values);
      return new StreamingState(id, worker) {
        private int batch;

        @Override
        public boolean next() {
          if (batch == batches) {
            return false;
          }
          if (batch % batchesPerMorsel == 0) {
            worker.morsels().morselClaimed(id, batch, batch + batchesPerMorsel, null);
          }
          int rows = 10;
          chunk.reset(rows);
          var view = values.openWriteView(0, rows);
          for (int row = 0; row < rows; row++) {
            view.setLong(row, (long) batch * rows + row);
          }
          chunk.selectAll(rows);
          batch++;
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "morsel source";
    }
  }

  /** Records the worker's morsel count after each successful pull. */
  private static final class Recorder implements PhysicalOperator {
    private final int id;
    private final PhysicalOperator child;
    private final List<Long> counts;

    Recorder(int id, PhysicalOperator child, List<Long> counts) {
      this.id = id;
      this.child = child;
      this.counts = counts;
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
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          if (!input.getNextTuple()) {
            return false;
          }
          counts.add(worker.morselCount());
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "morsel recorder";
    }
  }
}
