package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.JoinTestPlans.IdSource;
import io.github.semyonsinchenko.ladybug4j.processor.join.MaskBindings;
import io.github.semyonsinchenko.ladybug4j.processor.join.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import java.util.function.Consumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The semi masker: it passes every batch through unchanged, selection form, factorization, and
 * multiplicity included; its merged mask is exactly the union of the worker masks; a key spanning
 * several tables gets one mask per named table holding only that table's offsets; masks cannot be
 * read before they are merged, nor by a target started before its producer; with several workers no
 * target batch runs before the merge; null keys set no bit; and a steady-state batch stays within
 * the shell budget with no native allocation.
 */
class SemiMaskerTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());

  private static final ResultSetDescriptor DESCRIPTOR =
      new ResultSetDescriptor(
          List.of(
              JoinTestPlans.chunk(false, LogicalTypeId.INTERNAL_ID),
              JoinTestPlans.chunk(false, LogicalTypeId.INTERNAL_ID)));

  /** Records, per batch, both chunks' forms, selected IDs, and the multiplicity. */
  private static final class RecordingSink implements PhysicalOperator {
    final int id;
    final PhysicalOperator child;
    final List<String> batches = Collections.synchronizedList(new ArrayList<>());

    RecordingSink(int id, PhysicalOperator child) {
      this.id = id;
      this.child = child;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.RESULT_COLLECTOR;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of(child);
    }

    @Override
    public boolean isSink() {
      return true;
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      SelectionCursor cursor = new SelectionCursor();
      return new Sink() {
        @Override
        public void execute() {
          while (input.getNextTuple()) {
            StringBuilder batch = new StringBuilder("m=" + worker.resultSet().multiplicity());
            for (int c = 0; c < 2; c++) {
              DataChunk chunk = worker.chunk(c);
              VectorView ids = chunk.vector(0).view();
              batch.append(" ").append(chunk.state().selection().form()).append("[");
              cursor.reset(chunk.state().selection());
              for (int position = cursor.next(); position >= 0; position = cursor.next()) {
                batch.append(ids.tableIdAt(position)).append(':').append(ids.offsetAt(position));
                batch.append(',');
              }
              batch.append("]");
            }
            batches.add(batch.toString());
          }
        }

        @Override
        public void combine() {}

        @Override
        public void close() {}
      };
    }

    @Override
    public String describe() {
      return "recording sink";
    }
  }

  private static long[][][] batches(int count, int rows, long seed) {
    long[][][] batches = new long[count][rows][];
    for (int b = 0; b < count; b++) {
      for (int r = 0; r < rows; r++) {
        long value = (b * 7919L + r * 104_729L + seed) % 997;
        batches[b][r] = JoinTestPlans.id(value % 3 == 0 ? 9 : value % 3 == 1 ? 7 : 8, value);
      }
    }
    return batches;
  }

  private SemiMasker masker(int id, PhysicalOperator child, long[] tables) {
    return masker(id, child, tables, List.of());
  }

  private SemiMasker masker(
      int id, PhysicalOperator child, long[] tables, List<Integer> targetIds) {
    long[] cardinalities = new long[tables.length];
    java.util.Arrays.fill(cardinalities, 1000);
    return new SemiMasker(
        id,
        child,
        "k",
        new DataPos(0, 0),
        tables,
        cardinalities,
        targetIds,
        "BUILD_TO_PROBE",
        io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType.SCAN_NODE,
        new int[] {0, 1});
  }

  /** Runs every pipeline, hands the context to {@code inspect} before shared states close. */
  private void run(PhysicalPlan plan, int threads, Consumer<ExecutionContext> inspect) {
    ExecutionOptions options = ExecutionOptions.withThreads(threads);
    long baseline = governor.outstandingBytes();
    try (TaskScheduler scheduler = TaskScheduler.create(threads);
        MemoryScope scope = MemoryScope.create("masker", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options);
      context.start(plan);
      try {
        for (Pipeline pipeline : plan.pipelines()) {
          new Task(plan, pipeline, context).run(scheduler);
        }
        inspect.accept(context);
      } finally {
        for (OperatorSharedState state : context.sharedStates()) {
          if (state != null) {
            state.close();
          }
        }
      }
    }
    assertEquals(baseline, governor.outstandingBytes(), "mask words are released");
  }

  @Test
  void theMaskerPassesEveryBatchThroughUnchanged() {
    long[][][] first = batches(6, 300, 1);
    long[][][] second = batches(6, 5, 2);
    for (SelectionForm form : SelectionForm.values()) {
      RecordingSink plain = new RecordingSink(1, new IdSource(0, first, second, form, false, 6));
      run(TestPlans.plan(DESCRIPTOR, plain.child, plain), 1, context -> {});
      IdSource source = new IdSource(0, first, second, form, false, 6);
      RecordingSink masked = new RecordingSink(2, masker(1, source, new long[] {7, 9}));
      run(TestPlans.plan(DESCRIPTOR, source, masked.child, masked), 1, context -> {});
      assertEquals(plain.batches, masked.batches, form.name());
      assertEquals(6, masked.batches.size());
    }
  }

  @Test
  void theMergedMaskIsTheExactUnionOfEveryWorkersMask() {
    long[][][] script = batches(40, 200, 3);
    TreeSet<Long> expected7 = new TreeSet<>();
    TreeSet<Long> expected9 = new TreeSet<>();
    for (long[][] batch : script) {
      for (int row = 0; row < batch.length; row++) {
        if (!IdSource.selected(SelectionForm.INDEXED, row)) {
          continue;
        }
        if (batch[row][0] == 7) {
          expected7.add(batch[row][1]);
        } else if (batch[row][0] == 9) {
          expected9.add(batch[row][1]);
        }
      }
    }
    for (int threads : new int[] {1, 4}) {
      IdSource source =
          new IdSource(0, script, batches(40, 1, 4), SelectionForm.INDEXED, false, 40);
      SemiMasker masker = masker(1, source, new long[] {7, 9});
      TestPlans.CountingSink sink =
          new TestPlans.CountingSink(2, masker, new int[] {0}, false, null);
      run(
          TestPlans.plan(DESCRIPTOR, source, masker, sink),
          threads,
          context -> {
            SemiMasker.Masks masks = (SemiMasker.Masks) context.sharedState(1);
            assertMask(expected7, masks.merged(7));
            assertMask(expected9, masks.merged(9));
            assertNull(masks.merged(8), "a table the masker does not name has no mask");
            assertEquals(
                expected7.size() + expected9.size(),
                context.profile().get(QueryProfile.Metric.MASK_SET_OFFSETS, 1));
            assertEquals(2000, context.profile().get(QueryProfile.Metric.MASK_DOMAIN, 1));
          });
    }
  }

  @Test
  void nullKeysSetNoBit() {
    long[][][] script = batches(8, 100, 5);
    TreeSet<Long> expected7 = new TreeSet<>();
    for (long[][] batch : script) {
      for (int row = 0; row < batch.length; row++) {
        if (row % 3 == 0) {
          batch[row] = null;
        } else if (IdSource.selected(SelectionForm.INDEXED, row) && batch[row][0] == 7) {
          expected7.add(batch[row][1]);
        }
      }
    }
    for (int threads : new int[] {1, 4}) {
      IdSource source = new IdSource(0, script, batches(8, 1, 6), SelectionForm.INDEXED, false, 8);
      SemiMasker masker = masker(1, source, new long[] {7});
      TestPlans.CountingSink sink =
          new TestPlans.CountingSink(2, masker, new int[] {0}, false, null);
      run(
          TestPlans.plan(DESCRIPTOR, source, masker, sink),
          threads,
          context -> {
            SemiMasker.Masks masks = (SemiMasker.Masks) context.sharedState(1);
            assertMask(expected7, masks.merged(7));
            assertEquals(
                expected7.size(), context.profile().get(QueryProfile.Metric.MASK_SET_OFFSETS, 1));
          });
    }
  }

  private static void assertMask(TreeSet<Long> expected, SemiMask mask) {
    assertTrue(mask.isEnabled());
    assertEquals(expected.size(), mask.getNumMaskedNodes());
    for (long offset = 0; offset <= mask.getMaxOffset(); offset++) {
      assertEquals(expected.contains(offset), mask.isMasked(offset), "offset " + offset);
    }
  }

  @Test
  void masksCannotBeReadBeforeTheyAreMerged() {
    MemoryScope scope = MemoryScope.create("early", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(governor, scope, ExecutionOptions.withThreads(1));
    SemiMasker.Masks masks =
        new SemiMasker.Masks(
            0,
            context,
            new long[] {7},
            new long[] {100},
            io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType.SCAN_NODE);
    masks.register();
    assertThrows(IllegalStateException.class, () -> masks.merged(7));
    masks.close();
    scope.close();
    assertEquals(0, governor.outstandingBytes());
  }

  /**
   * A target pipeline resolves its masks when it starts. Started before its producer pipeline, or
   * before the producer finalized, it fails with the invariant error instead of reading no mask or
   * a partial one. Mapped plans order the producer first; this plan is hand-built.
   */
  @Test
  void aTargetStartedBeforeItsMaskerFinalizesFailsWithTheInvariantError() {
    long[][][] script = batches(2, 10, 7);
    IdSource source = new IdSource(0, script, batches(2, 1, 8), SelectionForm.ALL, false, 2);
    SemiMasker masker = masker(1, source, new long[] {7}, List.of(3));
    TestPlans.CountingSink sink = new TestPlans.CountingSink(2, masker, new int[] {0}, false, null);
    IdSource target = new IdSource(3, script, batches(2, 1, 9), SelectionForm.ALL, false, 2);
    TestPlans.CountingSink targetSink =
        new TestPlans.CountingSink(4, target, new int[] {0}, false, null);
    Pipeline producer =
        new Pipeline(0, List.of(source, masker, sink), List.of(), DESCRIPTOR, List.of());
    Pipeline consumer =
        new Pipeline(1, List.of(target, targetSink), List.of(producer), DESCRIPTOR, List.of());
    PhysicalPlan plan =
        new PhysicalPlan(
            targetSink,
            List.of(producer, consumer),
            TestPlans.byId(List.of(source, masker, sink, target, targetSink)),
            List.of("v"));
    try (MemoryScope scope = MemoryScope.create("unordered", ScopeRole.QUERY)) {
      ExecutionContext context =
          TestPlans.context(governor, scope, ExecutionOptions.withThreads(1));
      context.start(plan);
      try {
        assertEquals(List.of(1), java.util.Arrays.stream(context.maskersOf(3)).boxed().toList());
        IllegalStateException unstarted =
            assertThrows(
                IllegalStateException.class,
                () -> MaskBindings.resolve(context, context.maskersOf(3), new long[] {7}));
        assertTrue(unstarted.getMessage().contains("operator 1"), unstarted.getMessage());
        context.installSharedState(1, masker.createSharedState(context));
        IllegalStateException unmerged =
            assertThrows(
                IllegalStateException.class,
                () -> MaskBindings.resolve(context, context.maskersOf(3), new long[] {7}));
        assertTrue(
            unmerged.getMessage().contains("read before they were merged"), unmerged.getMessage());
      } finally {
        for (OperatorSharedState state : context.sharedStates()) {
          if (state != null) {
            state.close();
          }
        }
      }
    }
    assertEquals(0, governor.outstandingBytes(), "mask words are released");
  }

  /**
   * Reads the merged mask of masker {@code maskerId} for table 7 on every batch it passes through;
   * {@link SemiMasker.Masks#merged} fails before the masker's finalize, so a batch processed early
   * fails the run.
   */
  private static final class MaskObserver implements PhysicalOperator {
    final int id;
    final int maskerId;
    final PhysicalOperator child;
    final List<Long> observedCounts = Collections.synchronizedList(new ArrayList<>());

    MaskObserver(int id, int maskerId, PhysicalOperator child) {
      this.id = id;
      this.maskerId = maskerId;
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
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          if (!input.getNextTuple()) {
            return false;
          }
          SemiMasker.Masks masks = (SemiMasker.Masks) worker.execution().sharedState(maskerId);
          observedCounts.add(masks.merged(7).getNumMaskedNodes());
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "observes masker #" + maskerId;
    }
  }

  /**
   * With four workers on both pipelines, every batch of the target pipeline, on every worker, sees
   * the complete merged mask: the producer pipeline joined all its workers and finalized the masker
   * before the consumer pipeline started any morsel.
   */
  @Test
  void noTargetBatchOnAnyWorkerRunsBeforeTheMaskIsMerged() {
    long[][][] script = batches(64, 200, 11);
    TreeSet<Long> expected7 = new TreeSet<>();
    for (long[][] batch : script) {
      for (long[] id : batch) {
        if (id[0] == 7) {
          expected7.add(id[1]);
        }
      }
    }
    IdSource source = new IdSource(0, script, batches(64, 1, 12), SelectionForm.ALL, false, 64);
    SemiMasker masker = masker(1, source, new long[] {7}, List.of(3));
    TestPlans.CountingSink sink = new TestPlans.CountingSink(2, masker, new int[] {0}, false, null);
    IdSource target = new IdSource(3, script, batches(64, 1, 13), SelectionForm.ALL, false, 64);
    MaskObserver observer = new MaskObserver(4, 1, target);
    TestPlans.CountingSink targetSink =
        new TestPlans.CountingSink(5, observer, new int[] {0}, false, null);
    Pipeline producer =
        new Pipeline(0, List.of(source, masker, sink), List.of(), DESCRIPTOR, List.of());
    Pipeline consumer =
        new Pipeline(
            1, List.of(target, observer, targetSink), List.of(producer), DESCRIPTOR, List.of());
    PhysicalPlan plan =
        new PhysicalPlan(
            targetSink,
            List.of(producer, consumer),
            TestPlans.byId(List.of(source, masker, sink, target, observer, targetSink)),
            List.of("v"));
    run(plan, 4, context -> {});
    assertEquals(64, observer.observedCounts.size(), "every target batch was observed");
    for (long count : observer.observedCounts) {
      assertEquals(expected7.size(), count, "a target batch saw a partial mask");
    }
  }

  @Test
  @Tag("allocation")
  void aSteadyStateBatchStaysWithinTheShellBudget() {
    long[][][] script = batches(1, 2048, 5);
    long[] bytes = new long[2];
    long[] owners = new long[2];
    int[] counts = {10, 1010};
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      for (int round = 0; round < 6; round++) {
        for (int i = 0; i < 2; i++) {
          IdSource source =
              new IdSource(0, script, batches(1, 1, 6), SelectionForm.BITMASK, false, counts[i]);
          SemiMasker masker = masker(1, source, new long[] {7, 9});
          TestPlans.CountingSink sink =
              new TestPlans.CountingSink(2, masker, new int[] {0}, false, null);
          PhysicalPlan plan = TestPlans.plan(DESCRIPTOR, source, masker, sink);
          long ownersBefore = governor.metrics().snapshot().ownersAllocated();
          long before = scheduler.workerAllocatedBytes();
          try (MemoryScope scope = MemoryScope.create("budget", ScopeRole.QUERY)) {
            ExecutionContext context =
                TestPlans.context(governor, scope, ExecutionOptions.withThreads(1));
            context.start(plan);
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
          bytes[i] = scheduler.workerAllocatedBytes() - before;
          owners[i] = governor.metrics().snapshot().ownersAllocated() - ownersBefore;
        }
      }
    }
    assertEquals(owners[0], owners[1], "no native allocation per batch");
    long perBatch = Math.max(0, (bytes[1] - bytes[0]) / (counts[1] - counts[0]));
    long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    assertTrue(perBatch <= budget, perBatch + " heap bytes per batch, budget " + budget);
  }
}
