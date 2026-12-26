package io.github.semyonsinchenko.ladybug4j.binder.bound;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import java.util.List;

/**
 * One connected bound pattern: native {@code QueryGraph} with its nodes and relationships in native
 * insertion order, each present once by unique name.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record QueryGraph(List<NodeExpression> nodes, List<RelExpression> rels) {

  public QueryGraph {
    nodes = List.copyOf(nodes);
    rels = List.copyOf(rels);
  }
}
