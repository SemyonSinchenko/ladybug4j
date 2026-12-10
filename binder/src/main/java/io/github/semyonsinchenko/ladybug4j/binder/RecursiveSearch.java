package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.parser.query.QueryRelType;

/**
 * How the matches of a recursive relationship are searched (change 152): every path within the
 * bounds, or native's shortest-path kinds. {@code SHORTEST} keeps one path of the fewest hops per
 * destination, {@code ALL_SHORTEST} every such path; the weighted kinds do the same by the lowest
 * total weight of the {@code WSHORTEST} property.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public enum RecursiveSearch {
  VARIABLE_LENGTH,
  SHORTEST,
  ALL_SHORTEST,
  WEIGHTED_SHORTEST,
  ALL_WEIGHTED_SHORTEST;

  /** The search of a recursive relationship kind. */
  public static RecursiveSearch of(QueryRelType type) {
    return switch (type) {
      case VARIABLE_LENGTH_WALK, VARIABLE_LENGTH_TRAIL, VARIABLE_LENGTH_ACYCLIC -> VARIABLE_LENGTH;
      case SHORTEST -> SHORTEST;
      case ALL_SHORTEST -> ALL_SHORTEST;
      case WEIGHTED_SHORTEST -> WEIGHTED_SHORTEST;
      case ALL_WEIGHTED_SHORTEST -> ALL_WEIGHTED_SHORTEST;
      case NON_RECURSIVE -> throw new IllegalArgumentException("not a recursive kind");
    };
  }

  /** Whether this is one of the shortest-path kinds. */
  public boolean shortest() {
    return this != VARIABLE_LENGTH;
  }

  /** Whether paths are ranked by total weight rather than by hops. */
  public boolean weighted() {
    return this == WEIGHTED_SHORTEST || this == ALL_WEIGHTED_SHORTEST;
  }

  /** Whether every tied shortest path is kept rather than one per destination. */
  public boolean allPaths() {
    return this == ALL_SHORTEST || this == ALL_WEIGHTED_SHORTEST;
  }
}
