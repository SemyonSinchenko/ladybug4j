package io.github.semyonsinchenko.ladybug4j.processor;

import java.util.Map;

/**
 * The region stages one execution uses, keyed by the first operator ID of each bound region. A
 * region without a binding runs on its operators' scalar evaluators. The bindings are fixed for the
 * execution: every worker and batch of a region uses the same choice.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: one execution ({@code EXECUTION_GLOBAL}); read-only after creation.
 *
 * @param byFirstOperatorId the stage of each bound region
 */
public record StageBindings(Map<Integer, RegionStage> byFirstOperatorId) {

  /** No bound region: every region runs on its operators. */
  public static final StageBindings NONE = new StageBindings(Map.of());

  public StageBindings {
    byFirstOperatorId = Map.copyOf(byFirstOperatorId);
  }

  /** The stage bound to the region starting at {@code operatorId}, or {@code null}. */
  public RegionStage stageAt(int operatorId) {
    return byFirstOperatorId.get(operatorId);
  }

  /** Whether no region is bound. */
  public boolean isEmpty() {
    return byFirstOperatorId.isEmpty();
  }
}
