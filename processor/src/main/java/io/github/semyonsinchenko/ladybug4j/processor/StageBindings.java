package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanPredicateStage;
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
 * @param predicateKernels the bindings of scans' generated predicate stages ({@link
 *     PredicateScan}): by the scan's operator ID, then by predicate stage; a stage without a
 *     binding runs its interpreted evaluator. Fixed for the execution in interpreted, eager and
 *     tiered modes; in adaptive mode each binding compiles, warms and chooses its path as an
 *     operator stage does.
 * @param operatorStages the generated stages of hash, aggregate and top-k operators by operator ID;
 *     an operator without one runs interpreted. Their reports and live sources share {@code
 *     reports} and {@code live}, keyed by the operator's ID.
 */
public record StageBindings(
    Map<Integer, RegionStage> byFirstOperatorId,
    Map<Integer, RegionReport> reports,
    Map<Integer, RegionStatusSource> live,
    Map<Integer, Map<Integer, MeasuredStageBinding<ScanPredicateStage>>> predicateKernels,
    Map<Integer, OperatorStageBinding> operatorStages) {

  /**
   * How one region was compiled for an execution: its status ({@code GENERATED}, {@code
   * NOT_COMPILED}, or a fallback reason such as {@code COMPILE_FAILED}) and the nanoseconds its
   * statement spent compiling it, zero on a cache hit or when nothing was compiled.
   */
  public record RegionReport(String status, long compileNanos) {}

  /** No bound region: every region runs on its operators. */
  public static final StageBindings NONE =
      new StageBindings(Map.of(), Map.of(), Map.of(), Map.of(), Map.of());

  public StageBindings {
    byFirstOperatorId = Map.copyOf(byFirstOperatorId);
    reports = Map.copyOf(reports);
    live = Map.copyOf(live);
    Map<Integer, Map<Integer, MeasuredStageBinding<ScanPredicateStage>>> kernels =
        new java.util.HashMap<>();
    for (Map.Entry<Integer, Map<Integer, MeasuredStageBinding<ScanPredicateStage>>> extend :
        predicateKernels.entrySet()) {
      kernels.put(extend.getKey(), Map.copyOf(extend.getValue()));
    }
    predicateKernels = Map.copyOf(kernels);
    operatorStages = Map.copyOf(operatorStages);
  }

  /** Bindings of regions, reports, live sources and predicate kernels without operator stages. */
  public StageBindings(
      Map<Integer, RegionStage> byFirstOperatorId,
      Map<Integer, RegionReport> reports,
      Map<Integer, RegionStatusSource> live,
      Map<Integer, Map<Integer, MeasuredStageBinding<ScanPredicateStage>>> predicateKernels) {
    this(byFirstOperatorId, reports, live, predicateKernels, Map.of());
  }

  /** Bindings of regions, reports and live sources without predicate kernels. */
  public StageBindings(
      Map<Integer, RegionStage> byFirstOperatorId,
      Map<Integer, RegionReport> reports,
      Map<Integer, RegionStatusSource> live) {
    this(byFirstOperatorId, reports, live, Map.of(), Map.of());
  }

  /** Bindings of {@code byFirstOperatorId} without region reports or live sources. */
  public StageBindings(Map<Integer, RegionStage> byFirstOperatorId) {
    this(byFirstOperatorId, Map.of(), Map.of(), Map.of(), Map.of());
  }

  /** The predicate stage bindings of the scan {@code operatorId} by stage; empty when none. */
  public Map<Integer, MeasuredStageBinding<ScanPredicateStage>> predicateKernelsAt(int operatorId) {
    return predicateKernels.getOrDefault(operatorId, Map.of());
  }

  /** The generated stage binding of operator {@code operatorId}, or {@code null}. */
  public OperatorStageBinding operatorStageAt(int operatorId) {
    return operatorStages.get(operatorId);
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
