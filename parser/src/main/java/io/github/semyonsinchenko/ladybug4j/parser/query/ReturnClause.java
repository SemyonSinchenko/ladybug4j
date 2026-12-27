package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.Objects;

/** Native {@code ReturnClause}. */
public record ReturnClause(ProjectionBody projectionBody, SourceSpan span) {

  public ReturnClause {
    Objects.requireNonNull(projectionBody, "projectionBody");
    Objects.requireNonNull(span, "span");
  }
}
