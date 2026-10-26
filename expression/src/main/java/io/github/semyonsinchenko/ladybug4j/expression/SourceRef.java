package io.github.semyonsinchenko.ladybug4j.expression;

import java.util.Objects;

/**
 * The source of an expression, captured once at mapping so that evaluation errors can name it
 * without the binder: the parser span (code-point offsets, one-based line, zero-based column) and
 * the native rendering of the expression.
 *
 * <p>Lifetime: immutable plan data ({@code IMMUTABLE_PLAN}).
 */
public record SourceRef(int startOffset, int endOffset, int line, int column, String renderedText) {

  public SourceRef {
    if (startOffset < 0 || endOffset < startOffset || line < 1 || column < 0) {
      throw new IllegalArgumentException(
          "invalid source span " + startOffset + ".." + endOffset + " at " + line + ":" + column);
    }
    Objects.requireNonNull(renderedText, "renderedText");
  }
}
