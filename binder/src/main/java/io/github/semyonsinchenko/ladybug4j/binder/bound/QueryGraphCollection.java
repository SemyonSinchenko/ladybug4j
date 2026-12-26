package io.github.semyonsinchenko.ladybug4j.binder.bound;

import java.util.List;

/**
 * The connected components of one {@code MATCH} pattern in native merge order: native {@code
 * QueryGraphCollection} after {@code finalize}. Disconnected pattern parts stay separate graphs.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record QueryGraphCollection(List<QueryGraph> graphs) {

  public QueryGraphCollection {
    graphs = List.copyOf(graphs);
  }
}
