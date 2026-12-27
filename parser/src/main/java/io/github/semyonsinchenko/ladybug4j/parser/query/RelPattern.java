package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.model.QueryRelType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code RelPattern}. A fixed-length pattern has no recursive details and type {@link
 * QueryRelType#NON_RECURSIVE}; a variable-length one carries {@link RecursiveRelPatternInfo} and
 * one of the {@code VARIABLE_LENGTH_*} kinds.
 */
public record RelPattern(
    Optional<String> variable,
    List<String> tableNames,
    QueryRelType relType,
    ArrowDirection direction,
    List<PropertyEntry> properties,
    Optional<RecursiveRelPatternInfo> recursive,
    SourceSpan span) {

  public RelPattern {
    Objects.requireNonNull(variable, "variable");
    tableNames = List.copyOf(tableNames);
    Objects.requireNonNull(relType, "relType");
    Objects.requireNonNull(direction, "direction");
    properties = List.copyOf(properties);
    Objects.requireNonNull(recursive, "recursive");
    Objects.requireNonNull(span, "span");
    boolean variableLength =
        switch (relType) {
          case NON_RECURSIVE -> false;
          case VARIABLE_LENGTH_WALK,
              VARIABLE_LENGTH_TRAIL,
              VARIABLE_LENGTH_ACYCLIC,
              SHORTEST,
              ALL_SHORTEST,
              WEIGHTED_SHORTEST,
              ALL_WEIGHTED_SHORTEST ->
              true;
        };
    if (variableLength != recursive.isPresent()) {
      throw new IllegalArgumentException("only variable-length patterns carry recursive info");
    }
  }

  /** A non-recursive pattern without native recursive info. */
  public RelPattern(
      Optional<String> variable,
      List<String> tableNames,
      QueryRelType relType,
      ArrowDirection direction,
      List<PropertyEntry> properties,
      SourceSpan span) {
    this(variable, tableNames, relType, direction, properties, Optional.empty(), span);
  }
}
