package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Agg;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Outcome;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.AggregateStage;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.KeyHashStage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The processor seam of operator stages. A bound {@link KeyHashStage} stands for the aggregate
 * sink's interpreted key hashing with the same rows; an {@link OperatorStageTap} adopts a stage
 * only at a morsel boundary, never inside a morsel, and times only interpreted batches, one clock
 * pair per batch, flushed to its binding.
 */
@Timeout(120)
class OperatorStageTest {

  private static final LogicalTypeId INT64 = LogicalTypeId.INT64;
  private static final int SINK = 1;
  private static final int BATCHES = 64;

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  /** The reference key hash of {@code INT64} keys, as the interpreted path computes it. */
  private static final class ReferenceHash implements AggregateStage, KeyHashStage {
    final ConcurrentLinkedQueue<Long> morsels;
    final WorkerContext worker;
    boolean closed;

    ReferenceHash(WorkerContext worker, ConcurrentLinkedQueue<Long> morsels) {
      this.worker = worker;
      this.morsels = morsels;
    }

    @Override
    public void hashKeys(
        VectorView[] keys, int[] keyFlat, int[] tuples, int count, VectorView out) {
      morsels.add(worker.morselCount());
      for (int t = 0; t < count; t++) {
        int tuple = tuples[t];
        long hash = 0;
        for (int k = 0; k < keys.length; k++) {
          int row = keyFlat[k] >= 0 ? keyFlat[k] : tuple;
          long key =
              keys[k].isValid(row)
                  ? HashDefinitions.hashInteger(keys[k].getLong(row))
                  : NativeFormat.HASH_NULL;
          hash = k == 0 ? key : HashDefinitions.combine(hash, key);
        }
        out.setLong(tuple, hash);
      }
    }

    @Override
    public KeyHashStage groupKeys() {
      return this;
    }

    @Override
    public KeyHashStage distinctArgument(int aggregate) {
      return null;
    }

    @Override
    public boolean update(
        io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries entries,
        int count,
        VectorView[] arguments,
        int[][] positions,
        boolean[] perTuple,
        int[] selected,
        long[] multiplicities) {
      return false;
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  /** A binding whose stage is published once the measured time reaches the budget. */
  private static final class FakeBinding implements OperatorStageBinding {
    // A tick clock per thread, so concurrent workers do not advance each other's reading.
    final ThreadLocal<long[]> clock = ThreadLocal.withInitial(() -> new long[1]);
    final AtomicLong measuredNanos = new AtomicLong();
    final AtomicLong measuredBatches = new AtomicLong();
    final AtomicInteger created = new AtomicInteger();
    final ConcurrentLinkedQueue<Long> morsels = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<Long> adoptedAt = new ConcurrentLinkedQueue<>();
    final List<ReferenceHash> stages = new ArrayList<>();
    final boolean timed;
    final long budget;
    volatile boolean published;
    // A measured binding: fixed path averages, and the shared morsel count.
    boolean measured;
    double interpretedAverage = Double.NaN;
    double generatedAverage = Double.NaN;
    final AtomicLong boundaries = new AtomicLong();

    FakeBinding(boolean timed, long budget) {
      this.timed = timed;
      this.budget = budget;
      this.published = !timed;
    }

    @Override
    public OperatorStage.Factory current() {
      if (!published) {
        return null;
      }
      return worker -> {
        created.incrementAndGet();
        adoptedAt.add(worker.morselCount());
        ReferenceHash stage = new ReferenceHash(worker, morsels);
        synchronized (stages) {
          stages.add(stage);
        }
        return stage;
      };
    }

    @Override
    public boolean timed() {
      return timed;
    }

    @Override
    public long nanoTime() {
      return ++clock.get()[0];
    }

    @Override
    public boolean measured() {
      return measured;
    }

    @Override
    public long nextMorsel() {
      return boundaries.incrementAndGet();
    }

    @Override
    public double average(int path) {
      return path == INTERPRETED ? interpretedAverage : generatedAverage;
    }

    @Override
    public void addInterpreted(long nanos, long batches, ExecutionContext execution) {
      measuredBatches.addAndGet(batches);
      if (measuredNanos.addAndGet(nanos) >= budget) {
        published = true;
      }
    }
  }

  private static Source source() {
    List<Object[]> rows = new ArrayList<>();
    // Keys a million apart span more than a small-domain window, so every batch hashes.
    for (long v = 0; v < 50; v++) {
      rows.add(row(v % 7 == 0 ? null : v % 13 * 1_000_000, v));
    }
    return new Source(
            0,
            List.of(ChunkSpec.unflat(INT64, INT64)),
            List.of(Batch.of(rows.toArray(Object[][]::new))),
            BATCHES)
        .shiftingInt64(100, 4)
        .morselPerBatch();
  }

  private static PhysicalPlan plan() {
    return AggregateTestPlans.plan(
        source(),
        List.of(new DataPos(0, 0)),
        List.of(
            Agg.countStar(),
            Agg.of(
                io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind.SUM,
                0,
                1,
                INT64)));
  }

  private Outcome run(int threads, StageBindings bindings) {
    return AggregateTestPlans.run(
        plan(), ExecutionOptions.withThreads(threads), governor, bindings);
  }

  private static StageBindings bound(OperatorStageBinding binding) {
    return new StageBindings(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(SINK, binding));
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void aBoundKeyHashStageGivesTheInterpretedRows(int threads) {
    Outcome interpreted = run(threads, StageBindings.NONE);
    FakeBinding binding = new FakeBinding(false, 0);
    Outcome generated = run(threads, bound(binding));

    assertEquals(interpreted.rows(), generated.rows());
    assertTrue(binding.created.get() >= 1 && binding.created.get() <= threads);
    for (ReferenceHash stage : binding.stages) {
      assertTrue(stage.closed, "every worker closes its stage once");
    }
    QueryProfile profile = generated.profile();
    assertEquals(BATCHES, profile.get(QueryProfile.Metric.GENERATED_BATCHES, SINK));
    assertEquals(
        profile.get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, SINK),
        profile.get(QueryProfile.Metric.GENERATED_ROWS, SINK));
    assertEquals(0, profile.get(QueryProfile.Metric.INTERPRETED_REGION_NANOS, SINK));
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void aPublishedStageIsAdoptedAtAMorselBoundaryAndUntimedBatchesArePricedAtTheTimedAverage(
      int threads) {
    Outcome interpreted = run(threads, StageBindings.NONE);
    // A budget of 10 ticks: one tick per interpreted batch, flushed per morsel (one batch each).
    FakeBinding binding = new FakeBinding(true, 10);
    Outcome adaptive = run(threads, bound(binding));

    assertEquals(interpreted.rows(), adaptive.rows());
    QueryProfile profile = adaptive.profile();
    long generated = profile.get(QueryProfile.Metric.GENERATED_BATCHES, SINK);
    long interpretedBatches = profile.get(QueryProfile.Metric.INTERPRETED_BATCHES, SINK);
    assertEquals(BATCHES, generated + interpretedBatches, "every batch ran on one path");
    assertTrue(generated > 0, "the published stage ran");
    assertTrue(interpretedBatches >= 10, "nothing was published before the budget");
    // A timed batch reads one tick on the tick clock; untimed batches are priced at that average.
    assertEquals(interpretedBatches, binding.measuredNanos.get());
    assertEquals(interpretedBatches, binding.measuredBatches.get());
    assertEquals(
        interpretedBatches, profile.get(QueryProfile.Metric.INTERPRETED_REGION_NANOS, SINK));
    // A worker switched if it ran an interpreted morsel before adopting the stage; one whose first
    // morsel came after the publication starts on the stage and did not switch.
    long switched = binding.adoptedAt.stream().filter(morsel -> morsel > 1).count();
    assertEquals(switched, profile.get(QueryProfile.Metric.SWITCHED_WORKERS, SINK));
    // Each morsel is one batch, so a stage adopted at morsel m hashes morsels m, m+1, ... only:
    // the morsels it saw are exactly its generated batches, none before its adoption.
    assertEquals(generated, binding.morsels.size());
  }

  /**
   * A measured binding whose generated path is slower runs interpreted, except every 32nd morsel of
   * the binding, which explores the generated path and then switches back.
   */
  @Test
  void aMeasuredBindingRunsTheFasterPathAndExploresTheOther() {
    Outcome interpreted = run(1, StageBindings.NONE);
    FakeBinding binding = new FakeBinding(false, 0);
    binding.measured = true;
    binding.interpretedAverage = 1;
    binding.generatedAverage = 1_000;
    Outcome adaptive = run(1, bound(binding));

    assertEquals(interpreted.rows(), adaptive.rows());
    QueryProfile profile = adaptive.profile();
    long explored = binding.boundaries.get() / 32;
    assertTrue(explored > 0, "the run had a 32nd morsel");
    assertEquals(explored, profile.get(QueryProfile.Metric.GENERATED_BATCHES, SINK));
    assertEquals(BATCHES - explored, profile.get(QueryProfile.Metric.INTERPRETED_BATCHES, SINK));
    // Every explored morsel but a last one switches back at the next boundary.
    assertTrue(profile.get(QueryProfile.Metric.SWITCHED_BACK, SINK) >= explored - 1);
  }
}
