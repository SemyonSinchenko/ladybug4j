package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;

/**
 * A literal the grammar accepts but the native transformer cannot convert, reported as native
 * {@code common::ConversionException} renders it.
 *
 * <p>Native raises this from the string cast inside the transformer, after a successful parse, so
 * it is not a {@link ParserException}. The sources in this stage are a decimal integer literal
 * outside the INT64, INT128, and UINT128 ranges and a decimal real with a leading zero followed by
 * a digit (for example {@code 01.5}). {@link #span()} locates the literal on the original input.
 */
public final class ConversionException extends RuntimeException {

  /** Native {@code ConversionException} message prefix. */
  public static final String ERROR_PREFIX = "Conversion exception: ";

  private final SourceSpan span;

  ConversionException(String body, SourceSpan span) {
    super(ERROR_PREFIX + body);
    this.span = span;
  }

  /** The literal that failed to convert, on the original input. */
  public SourceSpan span() {
    return span;
  }
}
