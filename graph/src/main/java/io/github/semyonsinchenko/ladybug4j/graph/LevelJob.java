package io.github.semyonsinchenko.ladybug4j.graph;

/**
 * Borrowed round work for one exclusive worker slot. It must never wait for another job.
 *
 * <p>Lifetime: immutable callback contract ({@code IMMUTABLE_PLAN}); borrowed state belongs to the
 * execution.
 */
public interface LevelJob {
  void run(int slot);
}
