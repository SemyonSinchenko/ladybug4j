package io.github.semyonsinchenko.ladybug4j.binder;

/**
 * Native {@code QueryRelTypeUtils::getPathSemantic} for the recursive pattern kinds this stage
 * binds: walk keeps every path, trail rejects a repeated relationship, and acyclic rejects a
 * repeated node except between the last two positions. Every shortest-path kind is acyclic, as
 * native maps it (change 152).
 *
 * <p>{@code graph} has its own {@link io.github.semyonsinchenko.ladybug4j.graph.PathSemantic}
 * because it cannot depend on the binder; the physical mapper converts with an exhaustive switch.
 * Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public enum PathSemantic {
  WALK,
  TRAIL,
  ACYCLIC;

  /** The semantic native derives from a recursive relationship kind. */
  public static PathSemantic of(
      io.github.semyonsinchenko.ladybug4j.parser.query.QueryRelType type) {
    return switch (type) {
      case VARIABLE_LENGTH_WALK -> WALK;
      case VARIABLE_LENGTH_TRAIL -> TRAIL;
      case VARIABLE_LENGTH_ACYCLIC,
          SHORTEST,
          ALL_SHORTEST,
          WEIGHTED_SHORTEST,
          ALL_WEIGHTED_SHORTEST ->
          ACYCLIC;
      case NON_RECURSIVE -> throw new IllegalArgumentException("not a recursive kind");
    };
  }
}
