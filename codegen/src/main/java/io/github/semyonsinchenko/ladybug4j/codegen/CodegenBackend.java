package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStage;
import io.github.semyonsinchenko.ladybug4j.processor.StageBackend;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.KeyHashSchema;
import io.github.semyonsinchenko.ladybug4j.processor.scan.PredicateScan;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The database's code generation backend: lowers the expression-stage regions of mapped plans to
 * stage IR, compiles eligible ones through its bounded {@link StageCache}, and binds them per
 * prepared statement. Every region it cannot generate runs on its scalar evaluators unchanged, with
 * a recorded fallback reason; a fallback never changes results or fails a query.
 *
 * <p>Lowering happens after mapping and changes nothing of the physical plan: its operators,
 * pipelines, result-set layout, and explain text are identical with code generation on or off.
 *
 * <p>Lifetime: one database ({@code EXECUTION_GLOBAL}); thread-safe. It owns the cache of compiled
 * factories and nothing per execution.
 */
public final class CodegenBackend implements StageBackend {

  private final CodegenOptions options;
  private final StageCache cache;
  private final CompileService compileService;
  private final StageDemand demand;

  /** A backend over {@code options} whose stage profile stays in memory. */
  public CodegenBackend(CodegenOptions options) {
    this(options, null);
  }

  /**
   * A backend over {@code options} that reads and writes its stage profile under {@code profiles},
   * a work directory's {@code stage-profiles} directory; {@code null} keeps it in memory. In
   * adaptive mode the profile is read now and written after compilations at most once a minute and
   * when the backend closes.
   */
  public CodegenBackend(CodegenOptions options, Path profiles) {
    this.options = options;
    this.cache = new StageCache(options.cacheCapacity());
    boolean adaptive = options.mode() == CodegenOptions.Mode.ADAPTIVE;
    StageProfileStore store =
        adaptive
            ? StageProfileStore.open(profiles, java.time.Clock.systemUTC())
            : StageProfileStore.IN_MEMORY;
    // Demand records are a few longs each; keep four per cached class, so a key's demand survives
    // its class's eviction and a burst of new keys.
    this.demand =
        new StageDemand(
            4 * options.cacheCapacity(),
            store,
            adaptive && options.stageSeed() ? options.adaptiveTimeBudget().toNanos() : -1);
    this.compileService = adaptive ? new CompileService(cache, options, demand::saveIfDue) : null;
  }

  /** The backend's options. */
  public CodegenOptions options() {
    return options;
  }

  /**
   * Lowers every region of {@code plan}, and every predicate stage of its scans, and, in eager
   * mode, compiles or fetches each eligible stage. Never fails for a region that cannot be
   * generated.
   */
  @Override
  public StatementStages prepare(PhysicalPlan plan) {
    List<RegionCompilation> regions = new ArrayList<>();
    List<StatementStages.PredicateStage> predicates = new ArrayList<>();
    List<OperatorCompilation> operators = new ArrayList<>();
    java.util.Set<Integer> seen = new java.util.HashSet<>();
    // Verification compares a region's outputs, so it keeps every argument written.
    boolean fuse = options.mode() != CodegenOptions.Mode.INTERPRETED && !options.verify();
    for (Pipeline pipeline : plan.pipelines()) {
      RegionCompilation fusedRegion = null;
      for (ExpressionStageRegion region : pipeline.expressionStages()) {
        RegionCompilation compilation = RegionCompilation.analyze(pipeline, region, fuse);
        regions.add(compilation);
        if (compilation.fused != null) {
          fusedRegion = compilation;
        }
      }
      if (options.mode() == CodegenOptions.Mode.INTERPRETED) {
        continue;
      }
      for (PhysicalOperator operator : pipeline.operators()) {
        OperatorCompilation operatorStage = OperatorCompilation.analyze(operator);
        boolean fusedSink = fusedRegion != null && fusedRegion.fused.sinkId() == operator.id();
        if (fusedSink && operatorStage == null) {
          operatorStage = OperatorCompilation.of(KeyHashSchema.of(operator));
        }
        if (fusedSink) {
          // Adaptive mode keeps the sink's own update for batches its region runs interpreted.
          operatorStage.fuse(fusedRegion, options.mode() == CodegenOptions.Mode.ADAPTIVE);
        }
        if (operatorStage != null && seen.add(operator.id())) {
          operators.add(operatorStage);
        }
        if (operator instanceof PredicateScan scan) {
          List<ExpressionStageRegion> stages = scan.predicateStages();
          for (int stage = 0; stage < stages.size(); stage++) {
            predicates.add(
                new StatementStages.PredicateStage(
                    scan.id(), stage, RegionCompilation.analyze(pipeline, stages.get(stage))));
          }
        }
      }
    }
    StatementStages stages = new StatementStages(this, plan, regions, predicates, operators);
    if (options.mode() == CodegenOptions.Mode.EAGER) {
      stages.compile();
    }
    return stages;
  }

  /**
   * The generated stage of one region of a mapped pipeline, compiled or fetched now and bound to
   * the region's constants, or empty when the region falls back to its scalar evaluators.
   */
  public Optional<RegionStage> compile(ExpressionStageRegion region) {
    RegionCompilation compilation = RegionCompilation.analyze(null, region);
    compile(compilation);
    return compilation.generated() ? Optional.of(compilation.stage) : Optional.empty();
  }

  void compile(RegionCompilation region) {
    region.compile(cache, options);
  }

  StageCache cache() {
    return cache;
  }

  /** The compile demand by stage key of this database. */
  StageDemand demand() {
    return demand;
  }

  /** The adaptive compile service, or {@code null} outside adaptive mode. */
  CompileService compileService() {
    return compileService;
  }

  /**
   * The digests of every stage key this database prepared, sorted ascending; the stage seed
   * generator writes them. The demand is bounded, so a workload larger than it loses its oldest.
   */
  public java.util.List<String> stageDigests() {
    return demand.digests();
  }

  /**
   * Test seam: delays every adaptive compile by {@code millis}, so a test can publish a stage while
   * a long execution still has morsels. Production leaves it 0.
   */
  public void testCompileDelayMillis(long millis) {
    if (compileService != null) {
      compileService.testDelayMillis(millis);
    }
  }

  /**
   * Test seam: the clock adaptive regions measure their interpreted time with, for regions whose
   * workers start from now on. Production keeps {@link System#nanoTime}.
   */
  public void testClock(java.util.function.LongSupplier clock) {
    if (compileService != null) {
      compileService.testClock(clock);
    }
  }

  /**
   * Test seam: every class published from now on counts as warm at once, and workers always choose
   * a published generated path instead of measuring, so a test can pin the switch. Production
   * leaves it off; benchmarks use it to force the generated path.
   */
  public void testForceGenerated(boolean force) {
    demand.forceGenerated(force);
  }

  /**
   * Test seam: holds every adaptive compile until {@code gate} opens. Production leaves it null.
   */
  public void testCompileGate(java.util.concurrent.CountDownLatch gate) {
    if (compileService != null) {
      compileService.testGate(gate);
    }
  }

  /**
   * Stops the adaptive compile service within {@code timeout}: queued requests are cancelled and
   * running compiles get the bounded join. Returns whether every compile thread stopped; a compile
   * that outlives the timeout is reported like a worker that does not stop.
   */
  @Override
  public boolean close(Duration timeout) {
    if (compileService == null) {
      return true;
    }
    boolean stopped = compileService.close(timeout);
    demand.save();
    return stopped;
  }
}
