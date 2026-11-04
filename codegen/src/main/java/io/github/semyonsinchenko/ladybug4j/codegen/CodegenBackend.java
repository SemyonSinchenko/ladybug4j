package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStage;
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
public final class CodegenBackend {

  private final CodegenOptions options;
  private final StageCache cache;

  /** A backend over {@code options}. */
  public CodegenBackend(CodegenOptions options) {
    this.options = options;
    this.cache = new StageCache(options.cacheCapacity());
  }

  /** The backend's options. */
  public CodegenOptions options() {
    return options;
  }

  /**
   * Lowers every region of {@code plan} and, in eager mode, compiles or fetches each eligible
   * stage. Never fails for a region that cannot be generated.
   */
  public StatementStages prepare(PhysicalPlan plan) {
    List<RegionCompilation> regions = new ArrayList<>();
    for (Pipeline pipeline : plan.pipelines()) {
      for (ExpressionStageRegion region : pipeline.expressionStages()) {
        regions.add(RegionCompilation.analyze(pipeline, region));
      }
    }
    StatementStages stages = new StatementStages(this, plan, regions);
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
}
