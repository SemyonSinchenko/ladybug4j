package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.MeasuredStageBinding;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStageBinding;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStage;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStatusSource;
import io.github.semyonsinchenko.ladybug4j.processor.StageBackend;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanPredicateStage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The code generation state of one prepared statement: one {@link RegionCompilation} per region,
 * the execution count, and the current {@link StageBindings}.
 *
 * <p>Each execution reads its bindings once through {@link #bindingsForExecution()}; workers never
 * consult the statement or the cache, so one execution uses one fixed choice per region. In tiered
 * mode the execution numbered {@code tieredThreshold + 1} compiles synchronously before it reads
 * its bindings; a compilation never affects an execution that already started. A compile failure
 * binds the region to scalar permanently for the statement and records the reason.
 *
 * <p>Compilation runs under the statement's lock, and every wait for that lock is bounded by the
 * compile timeout. An execution that cannot get the lock in time runs on the bindings published so
 * far, which are scalar until the compilation finishes; the report and status accessors fail with
 * an {@link IllegalStateException} instead of waiting longer.
 *
 * <p>Lifetime: one prepared statement ({@code IMMUTABLE_PLAN} after compilation); thread-safe, so
 * one statement may run from several connections at once.
 */
public final class StatementStages implements StageBackend.Prepared {

  private final CodegenBackend backend;
  private final PhysicalPlan plan;
  private final List<RegionCompilation> regions;
  private final List<PredicateStage> predicates;
  private final List<OperatorCompilation> operators;
  private final List<AdaptiveRegion> adaptive;
  // Adaptive mode: the binding of every eligible predicate stage, by scan and stage.
  private final Map<Integer, Map<Integer, AdaptiveScanPredicate>> adaptivePredicates =
      new LinkedHashMap<>();
  private final ReentrantLock lock = new ReentrantLock();
  private final AtomicLong executions = new AtomicLong();
  private volatile boolean compiled;
  private volatile StageBindings bindings;

  /**
   * One predicate stage of a scan ({@code PredicateScan}): compiled with the statement's regions in
   * eager and tiered mode; in adaptive mode compiled in the background on the region trigger of its
   * key, warmed and chosen per morsel by measured time ({@link AdaptiveScanPredicate}). Interpreted
   * mode lowers none.
   */
  record PredicateStage(int operatorId, int stage, RegionCompilation compilation) {}

  StatementStages(
      CodegenBackend backend,
      PhysicalPlan plan,
      List<RegionCompilation> regions,
      List<PredicateStage> predicates) {
    this(backend, plan, regions, predicates, List.of());
  }

  StatementStages(
      CodegenBackend backend,
      PhysicalPlan plan,
      List<RegionCompilation> regions,
      List<PredicateStage> predicates,
      List<OperatorCompilation> operators) {
    this.backend = backend;
    this.plan = plan;
    this.regions = List.copyOf(regions);
    this.predicates = List.copyOf(predicates);
    this.operators = List.copyOf(operators);
    if (backend.options().mode() == CodegenOptions.Mode.ADAPTIVE) {
      this.adaptive = new ArrayList<>();
      Map<Integer, RegionStage> bound = new LinkedHashMap<>();
      Map<Integer, RegionStatusSource> live = new LinkedHashMap<>();
      for (RegionCompilation region : regions) {
        if (!region.eligible()) {
          continue;
        }
        region.key = region.key(backend.options());
        AdaptiveRegion adaptiveRegion =
            new AdaptiveRegion(region, backend.options(), backend.demand().of(region.key));
        StageCompiler.Outcome hit = backend.cache().peek(region.key);
        if (hit != null) {
          adaptiveRegion.finished(hit, 0, StageCache.Status.HIT);
        }
        this.adaptive.add(adaptiveRegion);
        int first = region.region.operatorIds().getFirst();
        bound.put(
            first,
            new AdaptiveRegionStage(
                adaptiveRegion, plan, backend.options(), backend.compileService()));
        live.put(first, adaptiveRegion);
      }
      for (PredicateStage predicate : this.predicates) {
        RegionCompilation compilation = predicate.compilation();
        if (!compilation.eligible()) {
          continue;
        }
        compilation.key = compilation.key(backend.options());
        AdaptiveRegion stageRegion =
            new AdaptiveRegion(
                compilation, backend.options(), backend.demand().of(compilation.key));
        StageCompiler.Outcome hit = backend.cache().peek(compilation.key);
        if (hit != null) {
          stageRegion.finished(hit, 0, StageCache.Status.HIT);
        }
        adaptivePredicates
            .computeIfAbsent(predicate.operatorId(), scan -> new LinkedHashMap<>())
            .put(
                predicate.stage(),
                new AdaptiveScanPredicate(
                    stageRegion, backend.compileService(), backend.options()));
      }
      for (Map.Entry<Integer, Map<Integer, AdaptiveScanPredicate>> scan :
          adaptivePredicates.entrySet()) {
        live.put(scan.getKey(), new ScanPredicateStatus(List.copyOf(scan.getValue().values())));
      }
      Map<Integer, OperatorStageBinding> operatorStages = new LinkedHashMap<>();
      for (OperatorCompilation operator : this.operators) {
        if (operator.failure != null || operator.parts().isEmpty()) {
          continue;
        }
        AdaptiveOperator adaptiveOperator =
            new AdaptiveOperator(
                operator,
                backend.compileService(),
                backend.cache(),
                backend.options(),
                backend.demand());
        operatorStages.put(operator.operatorId, adaptiveOperator);
        live.put(operator.operatorId, adaptiveOperator);
      }
      this.bindings = new StageBindings(bound, reports(), live, predicateKernels(), operatorStages);
    } else {
      this.adaptive = List.of();
      this.bindings = new StageBindings(Map.of(), reports(), Map.of(), Map.of());
    }
  }

  /**
   * Installs this statement's compile cancellation on {@code context}, so a cancelled execution
   * leaves a queued compile when it was the only waiter. Does nothing outside adaptive mode.
   */
  @Override
  public void attachExecutor(ExecutionContext context) {
    CompileService service = backend.compileService();
    if (service != null) {
      context.onCancellation(service::executionCancelled);
    }
  }

  /** Compiles every eligible region once and publishes the bindings. */
  void compile() {
    if (!acquire()) {
      return;
    }
    try {
      compileLocked();
    } finally {
      lock.unlock();
    }
  }

  private void compileLocked() {
    if (compiled) {
      return;
    }
    Map<Integer, RegionStage> bound = new LinkedHashMap<>();
    for (RegionCompilation region : regions) {
      backend.compile(region);
      if (region.generated()) {
        RegionStage stage =
            backend.options().verify()
                ? new VerifyingRegionStage(region.stage, plan)
                : region.stage;
        bound.put(region.region.operatorIds().getFirst(), stage);
      }
    }
    for (PredicateStage predicate : predicates) {
      backend.compile(predicate.compilation());
    }
    for (OperatorCompilation operator : operators) {
      if (operator.fusedRegion != null && !operator.fusedRegion.generated()) {
        // The region's class carries the sink's update: the unit falls back together.
        operator.fallBackWith(operator.fusedRegion);
      }
      operator.compile(backend.cache(), backend.options());
    }
    bindings = new StageBindings(bound, reports(), Map.of(), predicateKernels(), operatorStages());
    compiled = true;
  }

  /**
   * The bindings of the execution that is starting: counts it and, in tiered mode at the threshold,
   * compiles first. Interpreted mode always binds no region.
   */
  @Override
  public StageBindings bindingsForExecution() {
    long execution = executions.incrementAndGet();
    CodegenOptions options = backend.options();
    if (options.mode() == CodegenOptions.Mode.TIERED
        && !compiled
        && execution > options.tieredThreshold()) {
      compile();
    }
    return bindings;
  }

  /**
   * Each region's status by its first operator ID: {@code GENERATED}, {@code NOT_COMPILED}, or its
   * fallback reason.
   *
   * @throws IllegalStateException if a compilation of the statement holds its lock for longer than
   *     the compile timeout
   */
  @Override
  public Map<Integer, String> regionStatus() {
    requireLock("region status");
    try {
      Map<Integer, String> status = new LinkedHashMap<>();
      for (RegionCompilation region : regions) {
        int first = region.region.operatorIds().getFirst();
        status.put(first, statusFor(first, region));
      }
      return status;
    } finally {
      lock.unlock();
    }
  }

  /** The fixed bindings of the generated operator stages by operator ID. */
  private Map<Integer, OperatorStageBinding> operatorStages() {
    Map<Integer, OperatorStageBinding> stages = new LinkedHashMap<>();
    for (OperatorCompilation operator : operators) {
      if (operator.generated()) {
        stages.put(operator.operatorId, new OperatorCompilation.Fixed(operator.factory));
      }
    }
    return stages;
  }

  /**
   * The predicate stage bindings by scan and stage: in adaptive mode every eligible stage's
   * adaptive binding, otherwise a fixed binding of every generated stage; a stage that fell back is
   * absent.
   */
  private Map<Integer, Map<Integer, MeasuredStageBinding<ScanPredicateStage>>> predicateKernels() {
    Map<Integer, Map<Integer, MeasuredStageBinding<ScanPredicateStage>>> kernels =
        new LinkedHashMap<>();
    for (Map.Entry<Integer, Map<Integer, AdaptiveScanPredicate>> scan :
        adaptivePredicates.entrySet()) {
      kernels.put(scan.getKey(), new LinkedHashMap<>(scan.getValue()));
    }
    for (PredicateStage predicate : predicates) {
      if (adaptivePredicates.isEmpty() && predicate.compilation().generated()) {
        kernels
            .computeIfAbsent(predicate.operatorId(), scan -> new LinkedHashMap<>())
            .put(
                predicate.stage(),
                new FixedPredicate(GeneratedScanPredicate.factory(predicate.compilation().stage)));
      }
    }
    return kernels;
  }

  /** A predicate stage bound for the whole execution: interpreted, eager and tiered modes. */
  private record FixedPredicate(ScanPredicateStage.Factory current)
      implements MeasuredStageBinding<ScanPredicateStage> {

    @Override
    public boolean timed() {
      return false;
    }

    @Override
    public long nanoTime() {
      return 0;
    }

    @Override
    public void addInterpreted(long nanos, long batches, ExecutionContext execution) {}
  }

  /**
   * The live status of a scan's adaptive predicate stages, reported as one region: generated when
   * every stage is, otherwise the first other status; compile and queue times summed and maxed.
   */
  private record ScanPredicateStatus(List<AdaptiveScanPredicate> stages)
      implements RegionStatusSource {

    @Override
    public String status() {
      for (AdaptiveScanPredicate stage : stages) {
        String status = stage.region().status();
        if (!status.equals("GENERATED")) {
          return status;
        }
      }
      return "GENERATED";
    }

    @Override
    public long compileNanos() {
      long nanos = 0;
      for (AdaptiveScanPredicate stage : stages) {
        nanos += stage.region().compileNanos();
      }
      return nanos;
    }

    @Override
    public long queueWaitNanos() {
      long nanos = 0;
      for (AdaptiveScanPredicate stage : stages) {
        nanos = Math.max(nanos, stage.region().queueWaitNanos());
      }
      return nanos;
    }
  }

  private Map<Integer, StageBindings.RegionReport> reports() {
    Map<Integer, StageBindings.RegionReport> reports = new LinkedHashMap<>();
    for (RegionCompilation region : regions) {
      int first = region.region.operatorIds().getFirst();
      reports.put(
          first,
          new StageBindings.RegionReport(statusFor(first, region), compileNanos(first, region)));
    }
    for (OperatorCompilation operator : operators) {
      reports.put(
          operator.operatorId,
          new StageBindings.RegionReport(operator.status(), operator.compileNanos()));
    }
    // A scan reports its predicate stages as one region: generated when every stage is,
    // otherwise the first other status.
    for (PredicateStage predicate : predicates) {
      StageBindings.RegionReport previous = reports.get(predicate.operatorId());
      AdaptiveScanPredicate adaptiveStage =
          adaptivePredicates.getOrDefault(predicate.operatorId(), Map.of()).get(predicate.stage());
      String status =
          adaptiveStage != null ? adaptiveStage.region().status() : status(predicate.compilation());
      long nanos =
          adaptiveStage != null
              ? adaptiveStage.region().compileNanos()
              : predicate.compilation().compileNanos;
      if (previous == null) {
        reports.put(predicate.operatorId(), new StageBindings.RegionReport(status, nanos));
      } else {
        reports.put(
            predicate.operatorId(),
            new StageBindings.RegionReport(
                previous.status().equals("GENERATED") ? status : previous.status(),
                previous.compileNanos() + nanos));
      }
    }
    return reports;
  }

  /** The live adaptive region that starts at {@code firstOperatorId}, or {@code null}. */
  private AdaptiveRegion adaptiveAt(int firstOperatorId) {
    for (AdaptiveRegion region : adaptive) {
      if (region.compilation.region.operatorIds().getFirst() == firstOperatorId) {
        return region;
      }
    }
    return null;
  }

  private String statusFor(int firstOperatorId, RegionCompilation region) {
    AdaptiveRegion adaptiveRegion = adaptiveAt(firstOperatorId);
    return adaptiveRegion != null ? adaptiveRegion.status() : status(region);
  }

  private long compileNanos(int firstOperatorId, RegionCompilation region) {
    AdaptiveRegion adaptiveRegion = adaptiveAt(firstOperatorId);
    return adaptiveRegion != null ? adaptiveRegion.compileNanos() : region.compileNanos;
  }

  private static String status(RegionCompilation region) {
    if (region.generated()) {
      return "GENERATED";
    }
    FallbackReason fallback = region.fallback();
    return fallback == null ? "NOT_COMPILED" : fallback.name();
  }

  /** The lock compilations hold; tests hold it to exercise the bounded waits. */
  ReentrantLock compileLock() {
    return lock;
  }

  private boolean acquire() {
    try {
      return lock.tryLock(backend.options().compileTimeout().toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private void requireLock(String what) {
    if (!acquire()) {
      throw new IllegalStateException(
          "the "
              + what
              + " of this statement is unavailable: a compilation held its lock for more than "
              + backend.options().compileTimeout());
    }
  }

  /**
   * The code generation report: per pipeline and region, the covered operators, the barriers before
   * and after it, row domains, every run with its kind, domain, nodes, and materialized values, and
   * the status, cache status ({@code HIT}, {@code MISS}, {@code TIMEOUT}, {@code FAILED}, or {@code
   * NOT_COMPILED}), class size in bytes, and this statement's render and compile times. Timing
   * fields are on lines of their own starting with {@code time}.
   *
   * @throws IllegalStateException if a compilation of the statement holds its lock for longer than
   *     the compile timeout
   */
  @Override
  public String explain() {
    requireLock("code generation report");
    try {
      return explainLocked();
    } finally {
      lock.unlock();
    }
  }

  /** The report lines of one operator stage: the status, then each class. */
  private static void operatorStage(OperatorCompilation stage, StringBuilder out) {
    out.append("  ")
        .append(stage.label)
        .append(" #")
        .append(stage.operatorId)
        .append(" status ")
        .append(stage.status());
    if (stage.detail != null && !stage.generated()) {
      out.append(" (").append(stage.detail).append(')');
    }
    out.append('\n');
    if (stage.fusedRegion != null) {
      FusedArguments fused = stage.fusedRegion.fused;
      out.append("    fused arguments of REGION #")
          .append(stage.fusedRegion.region.operatorIds().getFirst())
          .append('\n');
      for (int a = 0; a < fused.roots().size(); a++) {
        int root = fused.roots().get(a);
        if (root >= 0) {
          StageIR.Node node = stage.fusedRegion.ir.nodes().get(root);
          out.append("      aggregate ")
              .append(a)
              .append(" n")
              .append(root)
              .append(' ')
              .append(node.kernel() == null ? node.op().name() : node.kernel().implementation())
              .append(" nodes ")
              .append(fused.closures().get(a))
              .append('\n');
        }
      }
    }
    for (OperatorCompilation.Part part : stage.parts()) {
      out.append("    ").append(part.ir.canonical());
      if (part.key != null) {
        out.append("    class ")
            .append(part.key.className())
            .append(" cache ")
            .append(part.cacheStatus == null ? "NOT_COMPILED" : part.cacheStatus.name())
            .append(' ')
            .append(part.classBytes)
            .append(" bytes\n")
            .append(
                String.format(
                    Locale.ROOT,
                    "    time render %.3fms compile %.3fms%n",
                    part.renderNanos / 1e6,
                    part.compileNanos / 1e6));
      }
    }
  }

  private String explainLocked() {
    StringBuilder out = new StringBuilder();
    CodegenOptions options = backend.options();
    out.append("CODEGEN mode=")
        .append(options.mode().name().toLowerCase(Locale.ROOT))
        .append(" verify=")
        .append(options.verify())
        .append('\n');
    for (Pipeline pipeline : plan.pipelines()) {
      out.append("PIPELINE ").append(pipeline.id()).append('\n');
      for (RegionCompilation region : regions) {
        if (region.pipeline == pipeline) {
          region(region, out);
        }
      }
      for (PredicateStage predicate : predicates) {
        if (predicate.compilation().pipeline == pipeline) {
          out.append("  SCAN PREDICATE #")
              .append(predicate.operatorId())
              .append(" stage ")
              .append(predicate.stage())
              .append('\n');
          region(predicate.compilation(), out);
        }
      }
      for (PhysicalOperator operator : pipeline.operators()) {
        for (OperatorCompilation stage : operators) {
          if (stage.operatorId == operator.id()) {
            operatorStage(stage, out);
          }
        }
      }
      // A recursive extend has no fused region: its relationship step always runs the build-time
      // kernels, whatever the mode.
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator instanceof RecursiveExtend recursive && recursive.hasEdgePredicate()) {
          out.append("  EDGE STEP ")
              .append(recursive.edgeStepKind())
              .append(" #")
              .append(operator.id())
              .append('\n');
        }
      }
    }
    return out.toString();
  }

  private void region(RegionCompilation region, StringBuilder out) {
    out.append("  REGION");
    for (int operator : region.region.operatorIds()) {
      PhysicalOperator physical = plan.operator(operator);
      out.append(" #").append(operator).append(' ').append(physical.type().name());
    }
    out.append('\n');
    if (region.pipeline != null) {
      boundaries(region, out);
    }
    AdaptiveRegion adaptiveRegion = adaptiveAt(region.region.operatorIds().getFirst());
    out.append("    status ")
        .append(adaptiveRegion != null ? adaptiveRegion.status() : status(region));
    FallbackReason fallback = region.fallback();
    if (fallback != null) {
      out.append(": ")
          .append(region.analysisDetail != null ? region.analysisDetail : region.compileDetail);
    }
    out.append('\n');
    StageIR ir = region.ir;
    if (ir == null) {
      return;
    }
    out.append("    domains");
    if (ir.domains().isEmpty()) {
      out.append(" flat only");
    }
    for (int d = 0; d < ir.domains().size(); d++) {
      out.append(" d").append(d).append("=chunk ").append(ir.domains().get(d));
    }
    out.append('\n');
    if (region.partition != null && region.eligible()) {
      // A bound class may have been emitted for a partition with fewer nodes per run.
      Partition partition = region.stage != null ? region.stage.partition : region.partition;
      for (Partition.Run run : partition.runs()) {
        out.append("    run ")
            .append(run.index())
            .append(' ')
            .append(
                switch (run.kind()) {
                  case ROWS -> "rows";
                  case BATCH -> "batch";
                })
            .append(run.domain() == StageIR.FLAT ? " flat" : " d" + ir.domainIndex(run.domain()))
            .append(" nodes ")
            .append(run.nodeCount())
            .append('\n');
        for (int node : run.prelude()) {
          node(region, ir.nodes().get(node), "      prelude ", out);
        }
        for (StageIR.Event event : run.events()) {
          if (event.action() instanceof StageIR.RefineSelection refine) {
            out.append("      refine n")
                .append(refine.node())
                .append(" step ")
                .append(refine.step())
                .append(" #")
                .append(refine.operatorId())
                .append('\n');
          } else {
            node(region, ir.nodes().get(event.node()), "      ", out);
          }
        }
      }
      if (region.fused != null) {
        out.append("    fused into AGGREGATE #").append(region.fused.sinkId()).append('\n');
        for (int node : new java.util.TreeSet<>(region.fused.nodes())) {
          node(region, ir.nodes().get(node), "      fused ", out);
        }
      }
      out.append("    materialized");
      if (partition.scratch().isEmpty()) {
        out.append(" none");
      }
      for (int node : partition.scratch()) {
        out.append(" n").append(node).append(' ').append(ir.nodes().get(node).physicalType());
      }
      out.append('\n');
      for (StageIR.WriteColumn write : ir.writes()) {
        out.append("    output ")
            .append(write.output())
            .append(" n")
            .append(write.node())
            .append(write.flat() ? " flat" : " plain")
            .append(" -> ")
            .append(write.target().chunkPosition())
            .append(':')
            .append(write.target().vectorPosition())
            .append(" #")
            .append(write.operatorId())
            .append(partition.fusedOutput(write.output()) ? " fused, not written" : "")
            .append('\n');
      }
    }
    if (region.key != null) {
      out.append("    class ")
          .append(region.key.className())
          .append(" cache ")
          .append(cacheStatus(region))
          .append(" class ")
          .append(region.classBytes)
          .append(" bytes\n");
      boolean hit = region.cacheStatus == StageCache.Status.HIT;
      out.append("    time render ")
          .append(millis(region.renderNanos))
          .append(hit ? " ms (cache hit, not rendered)\n" : " ms\n");
      out.append("    time compile ")
          .append(millis(region.compileNanos))
          .append(hit ? " ms (cache hit, not compiled)\n" : " ms\n");
    } else if (region.eligible()) {
      out.append("    cache NOT_COMPILED\n");
    }
    if (adaptiveRegion != null) {
      out.append("    adaptive batches=")
          .append(adaptiveRegion.batches())
          .append(" interpretedMs=")
          .append(millis(adaptiveRegion.nanos()))
          .append(" budgetMs=")
          .append(millis(backend.options().adaptiveTimeBudget().toNanos()))
          .append(" state=")
          .append(adaptiveRegion.state())
          .append('\n');
    }
  }

  /** The barriers that end the region: the operators before and after it in its pipeline. */
  private static void boundaries(RegionCompilation region, StringBuilder out) {
    List<PhysicalOperator> operators = region.pipeline.operators();
    int first = -1;
    int last = -1;
    for (int i = 0; i < operators.size(); i++) {
      if (region.region.operatorIds().contains(operators.get(i).id())) {
        first = first < 0 ? i : first;
        last = i;
      }
    }
    out.append("    barriers ")
        .append(first > 0 ? barrier(operators.get(first - 1)) : "none")
        .append(" before, ")
        .append(
            last >= 0 && last + 1 < operators.size() ? barrier(operators.get(last + 1)) : "none")
        .append(" after\n");
  }

  private static String barrier(PhysicalOperator operator) {
    return "#" + operator.id() + ' ' + operator.type().name();
  }

  private static String cacheStatus(RegionCompilation region) {
    if (region.compileFailure == FallbackReason.COMPILE_FAILED
        || region.compileFailure == FallbackReason.BYTECODE_BUDGET) {
      return "FAILED";
    }
    return region.cacheStatus == null ? "NOT_COMPILED" : region.cacheStatus.name();
  }

  private static void node(
      RegionCompilation region, StageIR.Node node, String indent, StringBuilder out) {
    Capabilities.Classification classification = region.classes.get(node.id());
    out.append(indent)
        .append('n')
        .append(node.id())
        .append(' ')
        // Constants and input columns have no kernel.
        .append(node.kernel() == null ? node.op().name() : node.kernel().implementation())
        .append(node.kernel() == null ? "" : node.kernel().inputTypes())
        .append(" inputs ")
        .append(node.inputs())
        .append(' ')
        .append(classification.nodeClass())
        .append(" (")
        .append(classification.reason())
        .append(") span ")
        .append(
            node.source() == null
                ? "none"
                : node.source().startOffset() + ".." + node.source().endOffset())
        .append('\n');
  }

  private static String millis(long nanos) {
    return String.format(Locale.ROOT, "%.3f", nanos / 1e6);
  }
}
