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
 * <p>Lifetime: one prepared statement ({@code IMMUTABLE_PLAN} after compilation); thread-safe, so
 * one statement may run from several connections at once.
 */
public final class StatementStages {

  private final CodegenBackend backend;
  private final PhysicalPlan plan;
  private final List<RegionCompilation> regions;
  private int executions;
  private boolean compiled;
  private StageBindings bindings = StageBindings.NONE;

  StatementStages(CodegenBackend backend, PhysicalPlan plan, List<RegionCompilation> regions) {
    this.backend = backend;
    this.plan = plan;
    this.regions = List.copyOf(regions);
  }

  /** Compiles every eligible region once and builds the bindings. */
  synchronized void compile() {
    if (compiled) {
      return;
    }
    compiled = true;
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
    bindings = new StageBindings(bound);
  }

  /**
   * The bindings of the execution that is starting: counts it and, in tiered mode at the threshold,
   * compiles first. Interpreted mode always returns {@link StageBindings#NONE}.
   */
  public synchronized StageBindings bindingsForExecution() {
    executions++;
    CodegenOptions options = backend.options();
    if (options.mode() == CodegenOptions.Mode.TIERED
        && !compiled
        && executions > options.tieredThreshold()) {
      compile();
    }
    return bindings;
  }

  /**
   * Each region's status by its first operator ID: {@code GENERATED}, {@code NOT_COMPILED}, or its
   * fallback reason.
   */
  public synchronized Map<Integer, String> regionStatus() {
    Map<Integer, String> status = new LinkedHashMap<>();
    for (RegionCompilation region : regions) {
      status.put(region.region.operatorIds().getFirst(), status(region));
    }
    return status;
  }

  private static String status(RegionCompilation region) {
    if (region.generated()) {
      return "GENERATED";
    }
    FallbackReason fallback = region.fallback();
    return fallback == null ? "NOT_COMPILED" : fallback.name();
  }

  /**
   * The code generation report (design D11): per pipeline and region, the covered operators, row
   * domains, every run with its nodes, classes, and species, the string path policy, selection
   * handling, materialized values, and the status, cache status, source size, and render and
   * compile times. Timing fields are on lines of their own starting with {@code time}.
   */
  public synchronized String explain() {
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
      out.append("    selection ALL dense vector path; BITMASK at or above ")
          .append(backend.options().denseThreshold())
          .append(" selected masked vector path; INDEXED and sparser BITMASK scalar selected\n");
      if (!CodegenTemplates.stringTemplateNodes(ir).isEmpty()) {
        out.append(
            "    strings StringKernelPolicy per batch and node; unconfirmed inputs scalar\n");
      }
    }
    if (region.key != null) {
      out.append("    class ")
          .append(region.key.className())
          .append(" cache ")
          .append(region.cacheStatus == null ? "NOT_COMPILED" : region.cacheStatus.name())
          .append(" source ")
          .append(region.sourceChars)
          .append(" chars\n");
      out.append("    time render ").append(millis(region.renderNanos)).append(" ms\n");
      out.append("    time compile ")
          .append(region.factory == null ? "-" : millis(region.factory.compileNanos()))
          .append(" ms\n");
    } else if (region.eligible()) {
      out.append("    cache NOT_COMPILED\n");
    }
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
              == io.github.semyonsinchenko.ladybug4j.common.types.PhysicalTypeId.BOOL) {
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
