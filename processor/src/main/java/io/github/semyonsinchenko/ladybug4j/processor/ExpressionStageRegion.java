package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import java.util.List;

/**
 * One generated-block region of a pipeline: a maximal run of adjacent filter and projection
 * operators, with the data positions it reads and writes. A later stage replaces the region's local
 * states with one compiled stage without touching the pipeline. CSR extends, flattens, limits,
 * sources, and sinks always end a region.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart; native dispatches evaluators per
 * operator).
 *
 * <p>Lifetime: immutable plan data ({@code IMMUTABLE_PLAN}).
 *
 * @param operatorIds the region's operator IDs from input to output
 * @param inputs the positions its expressions read that no operator of the region writes
 * @param outputs the positions its projections write
 */
public record ExpressionStageRegion(
    List<Integer> operatorIds, List<DataPos> inputs, List<DataPos> outputs) {

  public ExpressionStageRegion {
    operatorIds = List.copyOf(operatorIds);
    inputs = List.copyOf(inputs);
    outputs = List.copyOf(outputs);
  }
}
