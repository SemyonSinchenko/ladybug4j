package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStage;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.util.ArrayList;
import java.util.List;

/**
 * The adaptive-mode region stage (design D2/D6): it is the one binding every eligible region of an
 * adaptive statement gets, and each worker decides from the region's published compiled stage
 * whether to start generated or interpreted. It builds the region's scalar operator states over a
 * {@link HandOffTap} and, when a stage is already published, adopts the vectors those operators
 * install so the switch keeps the worker's chunk layout unchanged.
 *
 * <p>Lifetime: shared read-only by the workers of every execution of its prepared statement ({@code
 * IMMUTABLE_PLAN}).
 */
final class AdaptiveRegionStage implements RegionStage {

  final AdaptiveRegion region;
  final PhysicalPlan plan;
  final CodegenOptions options;
  final CompileService service;

  AdaptiveRegionStage(
      AdaptiveRegion region, PhysicalPlan plan, CodegenOptions options, CompileService service) {
    this.region = region;
    this.plan = plan;
    this.options = options;
    this.service = service;
  }

  /** The analyzed IR and partition of the region. */
  RegionCompilation compilation() {
    return region.compilation;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    HandOffTap tap = new HandOffTap(worker, input);
    List<OperatorLocalState> scalar = new ArrayList<>();
    try {
      OperatorLocalState state = tap;
      for (int operator : region.compilation.region.operatorIds()) {
        state = plan.operator(operator).createLocalState(worker, state);
        scalar.add(state);
      }
      AdaptiveRegionState adaptive =
          new AdaptiveRegionState(this, tap, scalar, worker, options, service);
      if (region.compilation.fused != null) {
        // The sink updates fused once this worker adopts the region's generated stage.
        FusedAggregateUpdate update = new FusedAggregateUpdate(region.compilation.fused);
        adaptive.fusedUpdate(update);
        worker.bindFusedUpdate(update);
      }
      tap.attach(adaptive);
      adaptive.start();
      return adaptive;
    } catch (RuntimeException | Error failure) {
      for (int i = scalar.size() - 1; i >= 0; i--) {
        try {
          scalar.get(i).close();
        } catch (RuntimeException ignored) {
          // The first failure is the one that matters.
        }
      }
      throw failure;
    }
  }
}
