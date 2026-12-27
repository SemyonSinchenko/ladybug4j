package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.Objects;

/**
 * A query that fails to bind. The message starts with its error category ({@code Binder exception:
 * }, {@code Catalog exception: }, {@code Conversion exception: }, {@code Runtime exception: }, or
 * none) and names the offending variable, value or type; it follows native Ladybug's wording where
 * one exists, which is not binding. The span locates the offending parsed construct on the original
 * query text.
 *
 * <p>Native raises some of these after binding (invalid {@code SKIP}/{@code LIMIT} values during
 * planning, aggregates outside a projection during mapping); Ladybug4j raises them at the end of
 * binding, so planning never sees them.
 */
public final class BinderException extends RuntimeException {

  private final SourceSpan span;

  public BinderException(String message, SourceSpan span) {
    super(message);
    this.span = Objects.requireNonNull(span, "span");
  }

  /** The span of the offending construct. */
  public SourceSpan span() {
    return span;
  }
}
