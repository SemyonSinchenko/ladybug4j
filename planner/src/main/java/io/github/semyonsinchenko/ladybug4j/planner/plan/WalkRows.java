package io.github.semyonsinchenko.ladybug4j.planner.plan;

/**
 * The rows a plain walk extend emits for the walk multiset. Native emits {@link #EVERY_WALK}; the
 * other forms are set by opt-in rules that prove the consumers above the extend tolerate them.
 */
public enum WalkRows {
  /** One row per walk, as native: a (source, destination, length) repeats once per walk. */
  EVERY_WALK,
  /** Each (source, destination, length) once: every consumer depends on the set of rows only. */
  DISTINCT,
  /**
   * Each (source, destination, length) once, carrying its walk count as the batch multiplicity:
   * every consumer above the extend honours multiplicity, so the rows it sees are the native rows.
   */
  WEIGHTED
}
