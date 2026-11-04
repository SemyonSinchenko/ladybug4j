package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;

/**
 * The first evaluation error of a batch: the native {@code v0.22.1} message unchanged as {@link
 * #getMessage()}, the failing expression's source span and rendering, and the failing row position
 * as structured fields, and the original native error as the cause. It is built only on the failure
 * path. After it is thrown, no result of the batch is published and the input selection is
 * unchanged.
 */
public final class ExpressionEvaluationException extends RuntimeException {

  private final SourceRef source;
  private final int row;

  public ExpressionEvaluationException(SourceRef source, int row, FunctionValueException cause) {
    super(cause.getMessage(), cause);
    this.source = source;
    this.row = row;
  }

  /** The failing expression's source span and rendering. */
  public SourceRef source() {
    return source;
  }

  /** The failing row position in the evaluated row domain. */
  public int row() {
    return row;
  }

  /** The message as the native client reports it, with the native exception-kind prefix. */
  public String nativeMessage() {
    return failure().nativeMessage();
  }

  /** The native value error. */
  public FunctionValueException failure() {
    return (FunctionValueException) getCause();
  }
}
