package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code RelPattern}. This stage rejects recursive relationships, so the rel type is always
 * {@link QueryRelType#NON_RECURSIVE} and native's recursive info is not modeled.
 */
public record RelPattern(
    Optional<String> variable,
    List<String> tableNames,
    QueryRelType relType,
    ArrowDirection direction,
    List<PropertyEntry> properties,
    SourceSpan span) {

  public RelPattern {
    Objects.requireNonNull(variable, "variable");
    tableNames = List.copyOf(tableNames);
    Objects.requireNonNull(relType, "relType");
    Objects.requireNonNull(direction, "direction");
    properties = List.copyOf(properties);
    Objects.requireNonNull(span, "span");
  }
}
