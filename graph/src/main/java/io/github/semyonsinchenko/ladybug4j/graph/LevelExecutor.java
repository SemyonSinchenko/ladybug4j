package io.github.semyonsinchenko.ladybug4j.graph;

/**
 * Dispatches a round and joins all jobs with bounded waits before returning. Slot indices are
 * exclusive within a round.
 *
 * <p>Lifetime: immutable callback contract ({@code IMMUTABLE_PLAN}); borrowed state belongs to the
 * execution.
 */
public interface LevelExecutor {
  int slots();

  void run(int jobs, LevelJob job);
}
