package io.github.semyonsinchenko.ladybug4j.main;

import java.util.List;

/**
 * Whether a database builds temporal adjacencies (change 149): derived, in-memory, time-ordered
 * relationship adjacencies that let an extend with a window predicate read only the edges inside
 * the window.
 *
 * <ul>
 *   <li>{@link Mode#OFF}: never built; every extend reads every edge.
 *   <li>{@link Mode#AUTO} (the default): built on first use by a query the physical mapper plans
 *       with one.
 *   <li>{@link Mode#EAGER}: as {@code AUTO}, and the relationship properties of {@code eager} are
 *       built when the database opens, for every inner table and stored direction of each.
 * </ul>
 *
 * <p>The names of {@code eager} are {@code table.property}, a relationship table and one of its
 * properties; {@link Database#open} fails before any query when a name is unknown or its property
 * has a type no temporal adjacency supports ({@code INT64}, {@code INT32}, {@code DATE}, or a
 * timestamp type).
 *
 * @param mode when structures are built
 * @param eager the {@code table.property} names built at open: non-empty for {@code EAGER}, empty
 *     otherwise
 */
public record TemporalAdjacencyOptions(Mode mode, List<String> eager) {

  /** When temporal adjacencies are built. */
  public enum Mode {
    OFF,
    AUTO,
    EAGER
  }

  public TemporalAdjacencyOptions {
    if (mode == null || eager == null) {
      throw new IllegalArgumentException("temporal adjacency mode and eager list are required");
    }
    eager = List.copyOf(eager);
    if ((mode == Mode.EAGER) == eager.isEmpty()) {
      throw new IllegalArgumentException(
          mode == Mode.EAGER
              ? "eager temporal adjacency needs at least one table.property"
              : "only eager temporal adjacency takes a table.property list");
    }
    for (String name : eager) {
      int dot = name.indexOf('.');
      if (dot <= 0 || dot == name.length() - 1 || name.indexOf('.', dot + 1) >= 0) {
        throw new IllegalArgumentException(
            "temporal adjacency property '" + name + "' is not table.property");
      }
    }
  }

  /** Temporal adjacencies off. */
  public static TemporalAdjacencyOptions off() {
    return new TemporalAdjacencyOptions(Mode.OFF, List.of());
  }

  /** Temporal adjacencies built on first use; the default. */
  public static TemporalAdjacencyOptions auto() {
    return new TemporalAdjacencyOptions(Mode.AUTO, List.of());
  }

  /** Temporal adjacencies of the {@code table.property} names {@code eager} built at open. */
  public static TemporalAdjacencyOptions eager(List<String> eager) {
    return new TemporalAdjacencyOptions(Mode.EAGER, eager);
  }

  /** Whether the database builds temporal adjacencies at all. */
  public boolean enabled() {
    return mode != Mode.OFF;
  }

  /** The relationship table of eager name {@code name}. */
  static String tableOf(String name) {
    return name.substring(0, name.indexOf('.'));
  }

  /** The property of eager name {@code name}. */
  static String propertyOf(String name) {
    return name.substring(name.indexOf('.') + 1);
  }
}
