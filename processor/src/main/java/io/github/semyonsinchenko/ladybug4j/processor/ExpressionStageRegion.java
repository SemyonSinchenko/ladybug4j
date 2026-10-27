package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import java.util.List;
import java.util.Set;

/**
 * One generated-block region of a pipeline: a maximal run of adjacent filter and projection
 * operators, with the data positions it reads and writes and its ordered steps. A later stage
 * replaces the region's local states with one compiled stage without touching the pipeline. CSR
 * extends, flattens, limits, sources, and sinks always end a region.
 *
 * <p>The record is the region's complete, self-contained description: a backend reads the steps,
 * not the operators, and reproduces exactly what the operators do per batch, including their
 * per-operator row counts.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart; native dispatches evaluators per
 * operator).
 *
 * <p>Lifetime: immutable plan data ({@code IMMUTABLE_PLAN}).
 *
 * @param operatorIds the region's operator IDs from input to output
 * @param inputs the positions its expressions read that no operator of the region writes
 * @param outputs the positions its projections write
 * @param steps one step per operator, in operator order
 * @param flatChunks the chunk positions whose rows are flat (one selected row) inside the region:
 *     flat and single-state groups, and every operator-owned chunk the region reads or writes
 */
public record ExpressionStageRegion(
    List<Integer> operatorIds,
    List<DataPos> inputs,
    List<DataPos> outputs,
    List<Step> steps,
    Set<Integer> flatChunks) {

  public ExpressionStageRegion {
    operatorIds = List.copyOf(operatorIds);
    inputs = List.copyOf(inputs);
    outputs = List.copyOf(outputs);
    steps = List.copyOf(steps);
    flatChunks = Set.copyOf(flatChunks);
    if (steps.size() != operatorIds.size()) {
      throw new IllegalArgumentException(
          steps.size() + " steps for " + operatorIds.size() + " operators");
    }
    for (int i = 0; i < steps.size(); i++) {
      if (steps.get(i).operatorId() != operatorIds.get(i)) {
        throw new IllegalArgumentException(
            "step " + i + " belongs to operator " + steps.get(i).operatorId());
      }
    }
  }

  /** One operator of the region. */
  public sealed interface Step permits FilterStep, ProjectionStep {

    /** The operator's ID. */
    int operatorId();

    /** The chunk positions whose selected sizes, times the multiplicity, are its output rows. */
    List<Integer> outputScope();
  }

  /**
   * A filter: keeps the rows of {@code rowDomain} whose predicate is a valid {@code true}, or, for
   * a flat predicate ({@code rowDomain == -1}), passes or drops the whole batch.
   *
   * @param rowDomain the chunk whose selection the predicate refines: the chunk of its first unflat
   *     input, or {@code -1} when every input is flat
   */
  public record FilterStep(
      int operatorId, ExpressionDescription predicate, int rowDomain, List<Integer> outputScope)
      implements Step {

    public FilterStep {
      outputScope = List.copyOf(outputScope);
    }
  }

  /**
   * A projection: evaluates each computed expression into its target, then folds the selected sizes
   * of {@code discardedGroups} into the multiplicity.
   */
  public record ProjectionStep(
      int operatorId,
      List<Computed> computed,
      List<Integer> discardedGroups,
      List<Integer> outputScope)
      implements Step {

    public ProjectionStep {
      computed = List.copyOf(computed);
      discardedGroups = List.copyOf(discardedGroups);
      outputScope = List.copyOf(outputScope);
    }
  }

  /**
   * One evaluated projection expression and where its result lives: an unflat result shares the row
   * domain of {@code target}'s chunk; a flat result is a one-row vector in the operator-owned chunk
   * at {@code target}.
   */
  public record Computed(ExpressionDescription description, DataPos target, boolean flat) {}
}
