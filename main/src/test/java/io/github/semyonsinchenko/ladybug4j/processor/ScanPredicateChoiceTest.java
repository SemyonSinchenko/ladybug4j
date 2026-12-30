package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanPredicateStage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

/**
 * The measured path choice of a node scan's predicate stage, which a {@link MeasuredStageTap} makes
 * per morsel as for an operator stage: a test binding wraps the stage's real generated kernel and a
 * tick clock, so the generated path measures a fixed number of ticks slower or faster per call than
 * the interpreted one, and a cold kernel costs extra until it reports enough calls. The scan reads
 * 8,192 nodes on one worker in one morsel per execution, so each execution is one path decision and
 * the choice carries over executions; {@code k = i % 1000} and the predicate {@code k < 20} keeps 2
 * % of the rows. Every run counts the reference rows. In adaptive mode the stage is compiled on its
 * trigger, not at prepare.
 */
class ScanPredicateChoiceTest {

  private static final int NODES = 4 * 2048;
  private static final int EXECUTIONS = 70;
  private static final String QUERY = "MATCH (n:N) WHERE n.k < 20 RETURN count(*)";
  private static final long EXPECTED = (long) NODES / 1000 * 20 + Math.min(NODES % 1000, 20);

  private static final CodegenBackend EAGER =
      new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
  private static final CodegenBackend ADAPTIVE =
      new CodegenBackend(
          CodegenOptions.defaults()
              .withMode(CodegenOptions.Mode.ADAPTIVE)
              .withAdaptiveTimeBudget(Duration.ZERO));

  private static final InMemoryStorage STORAGE = storage();

  private static InMemoryStorage storage() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "N", "id", property("id", LogicalTypeId.INT64), property("k", LogicalTypeId.INT64));
    Object[] ids = new Object[NODES];
    Object[] ks = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
      ks[i] = (long) (i % 1000);
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(catalog).column("N", "id", ids).column("N", "k", ks).build());
  }

  @AfterAll
  static void closeBackends() {
    PipelineFixture.closeBackend(ADAPTIVE);
  }

  /**
   * A binding over the stage's real kernel with a per-thread tick clock: every read advances it by
   * {@link #TICKS_PER_READ}, so an interpreted call measures that many ticks; a generated call adds
   * {@code generatedTicks} (negative for a faster kernel), plus {@code coldTicks} while the kernel
   * is cold. The kernel is cold until {@code warmAfterCalls} cold calls were reported; one claim at
   * a time, refused once the reported extra time passes a quarter of the interpreted time.
   */
  private static final class TickBinding implements MeasuredStageBinding<ScanPredicateStage> {
    static final long TICKS_PER_READ = 100;
    final ThreadLocal<long[]> clock = ThreadLocal.withInitial(() -> new long[1]);
    final ScanPredicateStage.Factory real;
    final PathChoice choice = new PathChoice();
    final long generatedTicks;
    final long coldTicks;
    final long warmAfterCalls;
    // Whether the current execution ran the generated kernel, and the largest morsel number seen.
    final AtomicBoolean ranGenerated = new AtomicBoolean();
    final AtomicLong largestMorsel = new AtomicLong();
    final AtomicLong coldCalls = new AtomicLong();
    final AtomicLong coldExtraNanos = new AtomicLong();
    final AtomicLong interpretedNanos = new AtomicLong();
    final AtomicLong claimedAfterRefusal = new AtomicLong();
    // The extra time reported under the current claim, and the most any one claim reported.
    final AtomicLong claimExtra = new AtomicLong();
    final AtomicLong largestClaimExtra = new AtomicLong();
    final AtomicBoolean coldClaim = new AtomicBoolean();
    volatile boolean refused;

    TickBinding(
        ScanPredicateStage.Factory real, long generatedTicks, long coldTicks, long warmAfterCalls) {
      this.real = real;
      this.generatedTicks = generatedTicks;
      this.coldTicks = coldTicks;
      this.warmAfterCalls = warmAfterCalls;
    }

    @Override
    public ScanPredicateStage.Factory current() {
      return worker -> {
        ScanPredicateStage kernel = real.create(worker);
        return new ScanPredicateStage() {
          @Override
          public int filter(DataChunk chunk, int start, int count, int[] kept, int keptOffset) {
            ranGenerated.set(true);
            largestMorsel.accumulateAndGet(worker.morselCount(), Math::max);
            clock.get()[0] += generatedTicks + (warm() ? 0 : coldTicks);
            return kernel.filter(chunk, start, count, kept, keptOffset);
          }

          @Override
          public void close() {
            kernel.close();
          }
        };
      };
    }

    @Override
    public boolean timed() {
      return false;
    }

    @Override
    public long nanoTime() {
      return clock.get()[0] += TICKS_PER_READ;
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
      if (coldExtraNanos.get() > 0.25 * interpretedNanos.get()) {
        refused = true;
        return false;
      }
      boolean claimed = coldClaim.compareAndSet(false, true);
      if (claimed && refused) {
        claimedAfterRefusal.incrementAndGet();
      }
      return claimed;
    }

    @Override
    public void releaseCold() {
      largestClaimExtra.accumulateAndGet(claimExtra.getAndSet(0), Math::max);
      assertTrue(coldClaim.getAndSet(false), "a claim is released once");
    }

    @Override
    public void addCold(long nanos, long extraNanos, long calls, long rows) {
      coldCalls.addAndGet(calls);
      coldExtraNanos.addAndGet(extraNanos);
      claimExtra.addAndGet(extraNanos);
    }

    @Override
    public void addInterpreted(long nanos, long batches, ExecutionContext execution) {
      interpretedNanos.addAndGet(nanos);
    }
  }

  private static PhysicalPlan plan() {
    return InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), QUERY);
  }

  private static ScanNodeTable scanOf(PhysicalPlan plan) {
    for (PhysicalOperator operator : plan.pipelines().getFirst().operators()) {
      if (operator instanceof ScanNodeTable scan) {
        return scan;
      }
    }
    throw new AssertionError(plan.explain());
  }

  /** The eager kernel of the scan's one predicate stage. */
  private static ScanPredicateStage.Factory realKernel(PhysicalPlan plan, int scan) {
    Map<Integer, MeasuredStageBinding<ScanPredicateStage>> stages =
        EAGER.prepare(plan).bindingsForExecution().predicateKernelsAt(scan);
    assertEquals(1, stages.size(), plan.explain());
    return (ScanPredicateStage.Factory) stages.get(0).current();
  }

  private static long count(PhysicalPlan plan, StageBindings bindings) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        Transaction transaction = STORAGE.transaction()) {
      MemoryScope scope = MemoryScope.create("scan predicate choice", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction, governor, scope, ExecutionOptions.withThreads(1), bindings);
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
      } finally {
        scope.close();
      }
      try (table) {
        return (Long) PipelineFixture.rows(table).getFirst().getFirst();
      }
    } finally {
      governor.close();
    }
  }

  private static long run(PhysicalPlan plan, int scan, TickBinding binding) {
    return count(
        plan,
        new StageBindings(
            Map.of(), Map.of(), Map.of(), Map.of(scan, Map.of(0, binding)), Map.of()));
  }

  /** Runs {@link #EXECUTIONS} executions and returns how many ran the generated kernel. */
  private static int generatedExecutions(PhysicalPlan plan, int scan, TickBinding binding) {
    int generated = 0;
    for (int execution = 0; execution < EXECUTIONS; execution++) {
      binding.ranGenerated.set(false);
      assertEquals(EXPECTED, run(plan, scan, binding));
      generated += binding.ranGenerated.get() ? 1 : 0;
    }
    assertTrue(binding.largestMorsel.get() <= 1, "one morsel per execution");
    return generated;
  }

  @Test
  void aSlowerPredicateKernelRunsOnlyOnExploringMorsels() {
    PhysicalPlan plan = plan();
    int scan = scanOf(plan).id();
    TickBinding binding = new TickBinding(realKernel(plan, scan), 10, 0, 0);
    int generated = generatedExecutions(plan, scan, binding);
    // The first morsel tries the preferred generated path, the second the interpreted one; after
    // them only every 32nd morsel explores.
    assertTrue(
        generated <= 2 + EXECUTIONS / PathChoice.EXPLORE_EVERY,
        "generated in " + generated + " of " + EXECUTIONS + " executions");
    assertTrue(binding.choice.preferred(PathChoice.INTERPRETED));
  }

  @Test
  void aColdPredicateKernelWarmsWithinItsShareAndIsThenPreferred() {
    PhysicalPlan plan = plan();
    int scan = scanOf(plan).id();
    TickBinding binding = new TickBinding(realKernel(plan, scan), -50, 300, 3);
    int generated = generatedExecutions(plan, scan, binding);
    assertTrue(binding.warm(), "the kernel became warm");
    assertTrue(binding.choice.preferred(PathChoice.GENERATED));
    // Each claim is granted within the share; the claimed morsel may pass it by its own extra.
    assertTrue(binding.largestClaimExtra.get() > 0);
    assertTrue(
        binding.coldExtraNanos.get()
            <= 0.25 * binding.interpretedNanos.get() + binding.largestClaimExtra.get(),
        binding.coldExtraNanos + " extra against " + binding.interpretedNanos + " interpreted");
    assertEquals(0, binding.claimedAfterRefusal.get());
    // Once warm and faster, the generated path runs on all but exploring morsels.
    assertTrue(generated >= EXECUTIONS / 2, "generated in " + generated + " executions");
  }

  @Test
  void adaptiveModeCompilesThePredicateOnItsTriggerAndRunsIt() throws InterruptedException {
    ADAPTIVE.testForceGenerated(true);
    PhysicalPlan plan = plan();
    int scan = scanOf(plan).id();
    StatementStages stages = ADAPTIVE.prepare(plan);
    StageBindings first = stages.bindingsForExecution();
    assertEquals(1, first.predicateKernelsAt(scan).size());
    assertEquals(null, first.predicateKernelsAt(scan).get(0).current(), "not compiled at prepare");
    assertEquals(EXPECTED, count(plan, first));
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    StageBindings bindings = stages.bindingsForExecution();
    while (bindings.predicateKernelsAt(scan).get(0).current() == null) {
      assertTrue(System.nanoTime() < deadline, "the predicate stage was published");
      Thread.sleep(10);
    }
    assertNotEquals(null, bindings.liveAt(scan));
    assertEquals("GENERATED", bindings.liveAt(scan).status());
    assertEquals(EXPECTED, count(plan, stages.bindingsForExecution()));
  }
}
