package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import java.util.Objects;

/**
 * A query that native Ladybug {@code v0.21.1} rejects. The message is the exact native client text,
 * including its exception-class prefix ({@code Binder exception: }, {@code Catalog exception: },
 * {@code Conversion exception: }, {@code Runtime exception: }, or none for native errors raised
 * without one); the span locates the offending parsed construct on the original query text.
 *
 * <p>Native raises some of these after binding (invalid {@code SKIP}/{@code LIMIT} values during
 * planning, aggregates outside a projection during mapping); Ladybug4j raises them at the end of
 * binding with the same text, so planning never sees them.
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
