package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import java.util.Optional;

/**
 * The read-only inputs of an {@link OptimizerRule} (change 161): the bound statement, the
 * statistics snapshot when it is usable, and the reason lines of the trace. It offers nothing that
 * reaches storage, native memory, execution state or another rule's state; an architecture test
 * keeps it so.
 *
 * <p>Lifetime: confined to one optimization on one thread ({@code WORKER_LOCAL}); a rule must not
 * keep it after {@link OptimizerRule#apply} returns.
 */
public interface RuleContext {

  BoundStatement statement();

  /** The statistics snapshot, present only when usable for the optimized database snapshot. */
  Optional<PlannerStatistics> statistics();

  /** Records one decision the running rule took or declined, as a reason line of the trace. */
  void reason(String reason);
}
