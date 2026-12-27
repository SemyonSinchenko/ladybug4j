package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.Objects;

/** Native {@code PatternElementChain}: one relationship and the node it leads to. */
public record PatternElementChain(RelPattern relationship, NodePattern node, SourceSpan span) {

  public PatternElementChain {
    Objects.requireNonNull(relationship, "relationship");
    Objects.requireNonNull(node, "node");
    Objects.requireNonNull(span, "span");
  }
}
