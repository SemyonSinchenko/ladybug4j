package io.github.semyonsinchenko.ladybug4j.graph;

/**
 * Borrowed stop signal, checked at source, level, morsel and neighbour-batch boundaries;
 * cancellation may throw.
 *
 * <p>Lifetime: immutable callback contract ({@code IMMUTABLE_PLAN}); borrowed state belongs to the
 * execution.
 */
public interface IterationControl {
  boolean stopRequested();

  /**
   * Selects the exclusive job slot's signal once at the job boundary. Stateless controls share this
   * instance.
   */
  default IterationControl forSlot(int slot) {
    return this;
  }
}
