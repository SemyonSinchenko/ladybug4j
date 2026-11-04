package io.github.semyonsinchenko.ladybug4j.processor;

import java.util.Map;

/**
 * The region stages one execution uses, keyed by the first operator ID of each bound region. A
 * region without a binding runs on its operators' scalar evaluators. In interpreted, eager, and
 * tiered modes the bindings are fixed for the execution: every worker and batch of a region uses
 * the same choice. In adaptive mode the bound stage selects per worker and morsel, and a published
 * choice reaches a worker only through the scheduler's happens-before edge.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: one execution ({@code EXECUTION_GLOBAL}); read-only after creation.
 *
 * @param byFirstOperatorId the stage of each bound region
 * @param reports the code generation status of every region, bound or not, by its first operator
 * @param live the live status sources of adaptive regions, empty outside adaptive mode
 */
public record StageBindings(
    Map<Integer, RegionStage> byFirstOperatorId,
    Map<Integer, RegionReport> reports,
    Map<Integer, RegionStatusSource> live) {

  /**
   * How one region was compiled for an execution: its status ({@code GENERATED}, {@code
   * NOT_COMPILED}, or a fallback reason such as {@code COMPILE_FAILED}) and the nanoseconds its
   * statement spent compiling it, zero on a cache hit or when nothing was compiled.
   */
  public record RegionReport(String status, long compileNanos) {}

  /** No bound region: every region runs on its operators. */
  public static final StageBindings NONE = new StageBindings(Map.of(), Map.of(), Map.of());

  public StageBindings {
    byFirstOperatorId = Map.copyOf(byFirstOperatorId);
    reports = Map.copyOf(reports);
    live = Map.copyOf(live);
  }

  /** Bindings of {@code byFirstOperatorId} without region reports or live sources. */
  public StageBindings(Map<Integer, RegionStage> byFirstOperatorId) {
    this(byFirstOperatorId, Map.of(), Map.of());
  }

  /** The stage bound to the region starting at {@code operatorId}, or {@code null}. */
  public RegionStage stageAt(int operatorId) {
    return byFirstOperatorId.get(operatorId);
  }

  /** The live source of the region starting at {@code operatorId}, or {@code null}. */
  public RegionStatusSource liveAt(int operatorId) {
    return live.get(operatorId);
  }

  /** Whether no region is bound. */
  public boolean isEmpty() {
    return byFirstOperatorId.isEmpty();
  }
}
