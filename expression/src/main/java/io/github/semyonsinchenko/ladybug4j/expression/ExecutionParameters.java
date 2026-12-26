package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.function.model.ListConstant;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant;

/**
 * The query parameter values of one execution, indexed by parameter index, in the runtime constant
 * forms of {@link ExpressionDescription.Literal}: {@code Boolean}, an integer constant in its
 * width's wrapper ({@code Long}, {@code Integer}, {@code Short} or {@code Byte}; {@code Integer}
 * also holds DATE days), {@code Double} or {@code Float}, {@link Utf8Constant} or {@code null}.
 * Built once per execution; plans hold only indices.
 *
 * <p>Lifetime: one execution; immutable and safe to share between its workers.
 */
public final class ExecutionParameters {

  /** No parameters; reading any index fails. */
  public static final ExecutionParameters NONE = new ExecutionParameters(new Object[0]);

  private final Object[] values;

  private ExecutionParameters(Object[] values) {
    this.values = values;
  }

  /** The values at their parameter indices; each is a literal constant form or {@code null}. */
  public static ExecutionParameters of(Object[] values) {
    Object[] copy = values.clone();
    for (Object value : copy) {
      if (value != null
          && !(value instanceof Boolean)
          && !(value instanceof Long)
          && !(value instanceof Integer)
          && !(value instanceof Short)
          && !(value instanceof Byte)
          && !(value instanceof Double)
          && !(value instanceof Float)
          && !(value instanceof Int128)
          && !(value instanceof Utf8Constant)
          && !(value instanceof ListConstant)) {
        throw new IllegalArgumentException(
            "not a parameter constant: " + value.getClass().getSimpleName());
      }
    }
    return copy.length == 0 ? NONE : new ExecutionParameters(copy);
  }

  public int size() {
    return values.length;
  }

  /**
   * The value at {@code index}.
   *
   * @throws IllegalStateException when this execution has no parameter at {@code index}, a plan
   *     that does not belong to the execution
   */
  public Object value(int index, SourceRef source) {
    if (index >= values.length) {
      throw new IllegalStateException(
          "no value for parameter " + source.renderedText() + " at index " + index);
    }
    return values[index];
  }

  @Override
  public String toString() {
    return "ExecutionParameters[" + values.length + "]";
  }
}
