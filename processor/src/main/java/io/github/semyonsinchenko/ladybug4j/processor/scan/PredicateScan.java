package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import java.util.List;

/**
 * A scan that evaluates scan predicates while its storage scan decodes a window ({@link
 * ScanNodeTable}, {@link ScanRelTable}): it lists one single-filter region per predicate stage, in
 * evaluation order, over its own chunk, and its worker-local filter evaluates a stage through the
 * kernel {@link StageBindings#predicateKernelsAt} binds for the scan's operator ID, else through
 * the stage's interpreted evaluator. The regions replace no operator and are not part of the
 * pipeline's expression stages.
 */
public interface PredicateScan extends PhysicalOperator {

  /** The predicate stages in evaluation order; empty when the scan takes no predicate. */
  List<ExpressionStageRegion> predicateStages();
}
