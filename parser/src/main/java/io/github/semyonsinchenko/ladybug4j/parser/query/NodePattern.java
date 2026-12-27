package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code NodePattern}. An anonymous node has an empty variable, never a generated name; a
 * variable repeated across pattern elements is kept as written and resolved by the binder.
 */
public record NodePattern(
    Optional<String> variable,
    List<String> tableNames,
    List<PropertyEntry> properties,
    SourceSpan span) {

  public NodePattern {
    Objects.requireNonNull(variable, "variable");
    tableNames = List.copyOf(tableNames);
    properties = List.copyOf(properties);
    Objects.requireNonNull(span, "span");
  }
}
