package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
    final FakeBinding binding;
    boolean closed;
    boolean called;

    ReferenceHash(WorkerContext worker, FakeBinding binding) {
      this.worker = worker;
      this.binding = binding;
      this.morsels = binding.morsels;
    }

    @Override
    public void hashKeys(
        VectorView[] keys, int[] keyFlat, int[] tuples, int count, VectorView out) {
      morsels.add(worker.morselCount());
      if (binding.failAfterCalls > 0 && binding.calls.incrementAndGet() >= binding.failAfterCalls) {
        throw new IllegalStateException("stage failure");
      }
      binding.clock.get()[0] +=
          binding.warm() ? binding.generatedExtraTicks : binding.coldExtraTicks;
      if (!called) {
        called = true;
        binding.clock.get()[0] += binding.firstCallExtraTicks;
      }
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
    // A measured binding: a real path choice over a clock that advances `ticksPerRead` per read
    // and `generatedExtraTicks` per generated batch, so both paths have fixed measured times.
    PathChoice choice;
    long ticksPerRead = 1;
    long generatedExtraTicks;
    // A cold stage: until `warmAfterCalls` generated calls were reported through `addCold` it is
    // not warm and costs `coldExtraTicks` per batch more; one claim at a time, refused once the
    // reported extra time passes a quarter of the reported interpreted time.
    long warmAfterCalls;
    long coldExtraTicks;
    // The first call of every stage instance costs this many ticks more (its warm-in).
    long firstCallExtraTicks;
    // The stage throws on its `failAfterCalls`-th call; zero never.
    long failAfterCalls;
    final AtomicLong calls = new AtomicLong();
    final AtomicBoolean coldClaim = new AtomicBoolean();
    final AtomicLong coldCalls = new AtomicLong();
    final AtomicLong coldExtraNanos = new AtomicLong();
    final AtomicLong interpretedNanos = new AtomicLong();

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
        ReferenceHash stage = new ReferenceHash(worker, this);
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
      return clock.get()[0] += ticksPerRead;
    }

    @Override
    public PathChoice choice() {
      return choice;
    }

    @Override
    public boolean warm() {
      return coldCalls.get() >= warmAfterCalls;
    }

    @Override
    public boolean claimCold() {
      return coldExtraNanos.get() <= 0.25 * interpretedNanos.get()
          && coldClaim.compareAndSet(false, true);
    }

    @Override
    public void releaseCold() {
      assertTrue(coldClaim.getAndSet(false), "a claim is released once");
    }

    @Override
    public void addCold(long nanos, long extraNanos, long calls, long rows) {
      assertTrue(coldClaim.get(), "cold work is reported under the claim");
      coldCalls.addAndGet(calls);
      coldExtraNanos.addAndGet(extraNanos);
    }

    @Override
    public void addInterpreted(long nanos, long batches, ExecutionContext execution) {
      interpretedNanos.addAndGet(nanos);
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

  /** A measured binding over a published stage that costs {@code extra} ticks per batch more. */
  private static FakeBinding measured(long extra) {
    FakeBinding binding = new FakeBinding(false, 0);
    binding.choice = new PathChoice();
    binding.ticksPerRead = 100;
    binding.generatedExtraTicks = extra;
    return binding;
  }

  /**
   * A generated path slower beyond the margin runs on the first two morsels (it starts preferred
   * and has no sample until its warm-in batch is past), then only every 32nd morsel; the
   * interpreted path is preferred for every worker from the flush that measured both. Each morsel
   * is one batch.
   */
  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void aSlowerStageRunsOnlyOnExploringMorselsForEveryWorker(int threads) {
    Outcome interpreted = run(threads, StageBindings.NONE);
    FakeBinding binding = measured(1_000);
    Outcome adaptive = run(threads, bound(binding));

    assertEquals(interpreted.rows(), adaptive.rows());
    QueryProfile profile = adaptive.profile();
    long generated = profile.get(QueryProfile.Metric.GENERATED_BATCHES, SINK);
    assertEquals(BATCHES, generated + profile.get(QueryProfile.Metric.INTERPRETED_BATCHES, SINK));
    assertTrue(binding.choice.preferred(PathChoice.INTERPRETED));
    assertEquals(1, profile.get(QueryProfile.Metric.SWITCHED_BACK, SINK));
    long exploring = BATCHES / PathChoice.EXPLORE_EVERY;
    if (threads == 1) {
      assertEquals(2 + exploring, generated);
    } else {
      // Workers that start before the first counted sample may each run two morsels generated.
      assertTrue(
          generated >= 2 + exploring && generated <= 2 * threads + exploring, "" + generated);
    }
  }

  /**
   * Within the margin the preferred path keeps running: an exploring morsel never changes it, so
   * exactly the explored morsels run interpreted (plus the interpreted warm-in and first sample).
   * The rule this replaces kept a worker on the explored path until its next exploration.
   */
  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void anExploringMorselReturnsToThePreferredPath(int threads) {
    Outcome interpreted = run(threads, StageBindings.NONE);
    // Generated 102 ticks per batch against interpreted 100: 2 %, inside the 3 % margin.
    FakeBinding binding = measured(2);
    Outcome adaptive = run(threads, bound(binding));

    assertEquals(interpreted.rows(), adaptive.rows());
    QueryProfile profile = adaptive.profile();
    long interpretedBatches = profile.get(QueryProfile.Metric.INTERPRETED_BATCHES, SINK);
    long exploring = BATCHES / PathChoice.EXPLORE_EVERY;
    assertTrue(binding.choice.preferred(PathChoice.GENERATED));
    assertEquals(0, profile.get(QueryProfile.Metric.SWITCHED_BACK, SINK));
    assertEquals(interpretedBatches, profile.get(QueryProfile.Metric.EXPLORED_MORSELS, SINK));
    if (threads == 1) {
      assertEquals(2 + exploring, interpretedBatches);
    } else {
      assertTrue(
          interpretedBatches >= 2 + exploring && interpretedBatches <= 2 * threads + exploring,
          "" + interpretedBatches);
    }
  }

  /**
   * A faster stage whose first call per instance is ten times slower is never judged by that call:
   * each worker's tap creates its own instance, and the first timed batch of each path in a tap is
   * a warm-in that reaches the demand but not the path choice. Each morsel is one batch.
   */
  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void theFirstCallOfANewStageIsNotGivenToThePathChoice(int threads) {
    Outcome interpreted = run(threads, StageBindings.NONE);
    // Generated 90 ticks per batch against interpreted 100, and 1,000 on each instance's first
    // call.
    FakeBinding binding = measured(-10);
    binding.firstCallExtraTicks = 900;
    Outcome adaptive = run(threads, bound(binding));

    assertEquals(interpreted.rows(), adaptive.rows());
    QueryProfile profile = adaptive.profile();
    assertTrue(binding.choice.preferred(PathChoice.GENERATED));
    assertEquals(0, profile.get(QueryProfile.Metric.SWITCHED_BACK, SINK));
    assertEquals(90.0, binding.choice.average(PathChoice.GENERATED), 1e-9);
    assertEquals(100.0, binding.choice.average(PathChoice.INTERPRETED), 1e-9);
    long generated = profile.get(QueryProfile.Metric.GENERATED_BATCHES, SINK);
    assertTrue(generated > BATCHES / 2, "" + generated);
  }

  /** A measured binding whose stage costs {@code coldExtra} ticks more until it is warm. */
  private static FakeBinding cold(long coldExtra, long warmAfterCalls, long warmExtra) {
    FakeBinding binding = measured(warmExtra);
    binding.coldExtraTicks = coldExtra;
    binding.warmAfterCalls = warmAfterCalls;
    return binding;
  }

  /**
   * A cold stage, three times slower than interpreted, warms on claimed morsels only, with its
   * extra time held to a quarter of the interpreted time; warm and faster, it is then preferred.
   * Cold samples never reach the path choice. Each morsel is one batch.
   */
  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void aColdStageWarmsWithinItsShareAndIsThenPreferred(int threads) {
    Outcome interpreted = run(threads, StageBindings.NONE);
    // Cold 300 ticks per batch, warm 70, interpreted 100; warm after two generated calls. The
    // second claim waits for 12 interpreted batches of the 64, which leaves room for any schedule.
    FakeBinding binding = cold(200, 2, -30);
    Outcome adaptive = run(threads, bound(binding));

    assertEquals(interpreted.rows(), adaptive.rows());
    QueryProfile profile = adaptive.profile();
    long coldBatches = profile.get(QueryProfile.Metric.COLD_BATCHES, SINK);
    long coldExtra = profile.get(QueryProfile.Metric.COLD_EXTRA_NANOS, SINK);
    long generated = profile.get(QueryProfile.Metric.GENERATED_BATCHES, SINK);
    assertEquals(BATCHES, generated + profile.get(QueryProfile.Metric.INTERPRETED_BATCHES, SINK));
    assertTrue(
        binding.warm(),
        () ->
            "cold calls "
                + binding.coldCalls.get()
                + ", extra "
                + binding.coldExtraNanos.get()
                + ", interpreted "
                + binding.interpretedNanos.get()
                + ", generated "
                + generated);
    assertFalse(binding.coldClaim.get(), "every claim was released");
    // A worker may read "not warm" just before the second call is reported and claim once more.
    assertTrue(coldBatches >= 2 && coldBatches <= 1 + threads, "" + coldBatches);
    assertEquals(coldExtra, binding.coldExtraNanos.get());
    // Each claim is granted within the share; the claimed morsel may pass it by its own extra.
    assertTrue(
        coldExtra <= 0.25 * binding.interpretedNanos.get() + 300, coldExtra + " extra nanos");
    assertTrue(binding.choice.preferred(PathChoice.GENERATED));
    assertTrue(generated > coldBatches, "the warm stage ran");
  }

  /** A stage that never warms spends at most its share and is never judged by its cold times. */
  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void aStageThatStaysColdSpendsOnlyItsShare(int threads) {
    Outcome interpreted = run(threads, StageBindings.NONE);
    FakeBinding binding = cold(200, Long.MAX_VALUE, 0);
    Outcome adaptive = run(threads, bound(binding));

    assertEquals(interpreted.rows(), adaptive.rows());
    QueryProfile profile = adaptive.profile();
    long coldBatches = profile.get(QueryProfile.Metric.COLD_BATCHES, SINK);
    assertEquals(coldBatches, profile.get(QueryProfile.Metric.GENERATED_BATCHES, SINK));
    assertTrue(coldBatches >= 1 && coldBatches < BATCHES / 2, "" + coldBatches);
    assertFalse(binding.coldClaim.get(), "every claim was released");
    assertTrue(
        binding.coldExtraNanos.get() <= 0.25 * binding.interpretedNanos.get() + 300,
        binding.coldExtraNanos.get() + " extra nanos");
    assertTrue(Double.isNaN(binding.choice.average(PathChoice.GENERATED)));
  }

  /** A failure inside a cold morsel releases the claim, and the warm-up so far is kept. */
  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void aFailureInAColdMorselReleasesTheClaim(int threads) {
    FakeBinding binding = cold(200, Long.MAX_VALUE, 0);
    binding.failAfterCalls = 1;
    long outstanding = governor.outstandingBytes();
    assertThrows(RuntimeException.class, () -> run(threads, bound(binding)));

    assertFalse(binding.coldClaim.get(), "the claim was released");
    assertEquals(outstanding, governor.outstandingBytes(), "no buffer leaked");
    // A later execution claims again and continues the warm-up.
    binding.failAfterCalls = 0;
    run(threads, bound(binding));
    assertTrue(binding.coldCalls.get() >= 1);
    assertFalse(binding.coldClaim.get());
  }
}
