package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStage;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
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
public final class StatementStages {

  private final CodegenBackend backend;
  private final PhysicalPlan plan;
  private final List<RegionCompilation> regions;
  private final ReentrantLock lock = new ReentrantLock();
  private final AtomicLong executions = new AtomicLong();
  private volatile boolean compiled;
  private volatile StageBindings bindings;

  StatementStages(CodegenBackend backend, PhysicalPlan plan, List<RegionCompilation> regions) {
    this.backend = backend;
    this.plan = plan;
    this.regions = List.copyOf(regions);
    this.bindings = new StageBindings(Map.of(), reports());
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
    bindings = new StageBindings(bound, reports());
    compiled = true;
  }

  /**
   * The bindings of the execution that is starting: counts it and, in tiered mode at the threshold,
   * compiles first. Interpreted mode always binds no region.
   */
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
  public Map<Integer, String> regionStatus() {
    requireLock("region status");
    try {
      Map<Integer, String> status = new LinkedHashMap<>();
      for (RegionCompilation region : regions) {
        status.put(region.region.operatorIds().getFirst(), status(region));
      }
      return status;
    } finally {
      lock.unlock();
    }
  }

  private Map<Integer, StageBindings.RegionReport> reports() {
    Map<Integer, StageBindings.RegionReport> reports = new LinkedHashMap<>();
    for (RegionCompilation region : regions) {
      reports.put(
          region.region.operatorIds().getFirst(),
          new StageBindings.RegionReport(status(region), region.compileNanos));
    }
    return reports;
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
   * The code generation report (design D11): per pipeline and region, the covered operators, the
   * barriers before and after it, row domains, every run with its nodes, classes, and species,
   * materialized values, selection handling per row domain, the string path of each string node,
   * and the status, cache status ({@code HIT}, {@code MISS}, {@code TIMEOUT}, {@code FAILED}, or
   * {@code NOT_COMPILED}), source size, and this statement's render and compile times. Timing
   * fields are on lines of their own starting with {@code time}.
   *
   * @throws IllegalStateException if a compilation of the statement holds its lock for longer than
   *     the compile timeout
   */
  public String explain() {
    requireLock("code generation report");
    try {
      return explainLocked();
    } finally {
      lock.unlock();
    }
  }

  private String explainLocked() {
    StringBuilder out = new StringBuilder();
    CodegenOptions options = backend.options();
    out.append("CODEGEN mode=")
        .append(options.mode().name().toLowerCase(Locale.ROOT))
        .append(" verify=")
        .append(options.verify())
        .append(" denseThreshold=")
        .append(options.denseThreshold())
        .append(' ')
        .append(backend.policy().render())
        .append('\n');
    for (Pipeline pipeline : plan.pipelines()) {
      out.append("PIPELINE ").append(pipeline.id()).append('\n');
      for (RegionCompilation region : regions) {
        if (region.pipeline == pipeline) {
          region(region, out);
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
    out.append("    status ").append(status(region));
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
      Partition partition = region.partition;
      for (Partition.Run run : partition.runs()) {
        out.append("    run ")
            .append(run.index())
            .append(' ')
            .append(
                switch (run.kind()) {
                  case VECTOR -> "vector block";
                  case ISLAND -> run.fallible() ? "scalar island (fallible)" : "scalar island";
                  case BATCH -> "batch";
                })
            .append(run.domain() == StageIR.FLAT ? " flat" : " d" + ir.domainIndex(run.domain()))
            .append(runSpecies(region, run))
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
            .append('\n');
      }
      selection(region, out);
      strings(region, out);
    }
    if (region.key != null) {
      out.append("    class ")
          .append(region.key.className())
          .append(" cache ")
          .append(cacheStatus(region))
          .append(" source ")
          .append(region.sourceChars)
          .append(" chars\n");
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

  /**
   * The selection handling of each row domain: a domain with a vector block takes the dense or
   * masked vector loop for {@code ALL} and dense bitmasks, and the scalar selected loop otherwise;
   * a domain without one evaluates every node per selected row.
   */
  private void selection(RegionCompilation region, StringBuilder out) {
    StageIR ir = region.ir;
    for (int d = 0; d < ir.domains().size(); d++) {
      boolean vector = false;
      for (Partition.Run run : region.partition.runs()) {
        vector |= run.kind() == Partition.Kind.VECTOR && run.domain() == ir.domains().get(d);
      }
      out.append("    selection d").append(d);
      if (vector) {
        out.append(" ALL dense vector loop; BITMASK at or above ")
            .append(backend.options().denseThreshold())
            .append(" selected masked vector loop; INDEXED and sparser BITMASK scalar selected\n");
      } else {
        out.append(" no vector block; every form scalar selected per row\n");
      }
    }
    if (ir.domains().isEmpty()) {
      out.append("    selection flat only; once per batch\n");
    }
  }

  /** The string path of each string equality or containment node of the region. */
  private static void strings(RegionCompilation region, StringBuilder out) {
    StageIR ir = region.ir;
    for (int node : CodegenTemplates.stringTemplateNodes(ir)) {
      StageIR.Node call = ir.nodes().get(node);
      StageIR.Node left = ir.nodes().get(call.inputs().get(0));
      StageIR.Node column =
          left.op() == StageIR.Op.LITERAL ? ir.nodes().get(call.inputs().get(1)) : left;
      String fact =
          region.stage != null ? region.stage.inputFact(column.column()).name() : "UNKNOWN";
      out.append("    string n")
          .append(node)
          .append(' ')
          .append(call.kernel().implementation())
          .append(" input i")
          .append(column.column())
          .append(" fact ")
          .append(fact)
          .append(
              fact.equals("UNKNOWN")
                  ? ": scalar byte path (no producer confirms ASCII)\n"
                  : ": StringKernelPolicy decides per batch\n");
    }
  }

  private static String cacheStatus(RegionCompilation region) {
    if (region.compileFailure == FallbackReason.COMPILE_FAILED
        || region.compileFailure == FallbackReason.SOURCE_BUDGET) {
      return "FAILED";
    }
    return region.cacheStatus == null ? "NOT_COMPILED" : region.cacheStatus.name();
  }

  private String runSpecies(RegionCompilation region, Partition.Run run) {
    if (run.kind() != Partition.Kind.VECTOR) {
      return "";
    }
    StringBuilder species = new StringBuilder();
    for (StageIR.Event event : run.events()) {
      if (event.action() != null) {
        continue;
      }
      StageIR.Node node = region.ir.nodes().get(event.node());
      if (region.classes.get(node.id()).nodeClass() != NodeClass.VECTOR_MASKED
          || node.kernel().inputTypes().getFirst()
              == io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId.BOOL) {
        continue;
      }
      String name =
          SpeciesPolicy.vectorClass(node.kernel().inputTypes().getFirst())
              + ".SPECIES_"
              + backend.policy().vectorBits();
      if (species.indexOf(name) < 0) {
        species.append(species.isEmpty() ? " species " : ", ").append(name);
      }
    }
    return species.isEmpty() ? " species none (64-row words)" : species.toString();
  }

  private static void node(
      RegionCompilation region, StageIR.Node node, String indent, StringBuilder out) {
    Capabilities.Classification classification = region.classes.get(node.id());
    out.append(indent)
        .append('n')
        .append(node.id())
        .append(' ')
        .append(node.kernel().implementation())
        .append(node.kernel().inputTypes())
        .append(" inputs ")
        .append(node.inputs())
        .append(' ')
        .append(classification.nodeClass())
        .append(" (")
        .append(classification.reason())
        .append(") span ")
        .append(node.source().startOffset())
        .append("..")
        .append(node.source().endOffset())
        .append('\n');
  }

  private static String millis(long nanos) {
    return String.format(Locale.ROOT, "%.3f", nanos / 1e6);
  }
}
