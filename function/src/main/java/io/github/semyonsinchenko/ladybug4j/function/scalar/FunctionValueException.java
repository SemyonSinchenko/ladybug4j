package io.github.semyonsinchenko.ladybug4j.function.scalar;

/**
 * A native value error raised while evaluating a function: a {@code ConversionException}, such as
 * an unparsable date string, a {@code RuntimeException}, such as a list index out of range, or an
 * {@code OverflowException}, such as an {@code INT64} addition out of range. The message is the
 * native text without the exception-kind prefix; {@link #nativeMessage()} adds it as the native
 * client reports it.
 */
public final class FunctionValueException extends RuntimeException {

  /** The native exception class, which fixes the reported prefix. */
  public enum Kind {
    CONVERSION("Conversion exception: "),
    RUNTIME("Runtime exception: "),
    OVERFLOW("Overflow exception: ");

    private final String prefix;

    Kind(String prefix) {
      this.prefix = prefix;
    }
  }

  private final Kind kind;

  /** A native {@code ConversionException}. */
  public FunctionValueException(String message) {
    this(Kind.CONVERSION, message);
  }

  public FunctionValueException(Kind kind, String message) {
    super(message);
    this.kind = java.util.Objects.requireNonNull(kind, "kind");
  }

  /**
   * A native {@code ConversionException}, for definitions, whose shape rule forbids {@code new}.
   */
  public static FunctionValueException conversion(String message) {
    return new FunctionValueException(message);
  }

  /** A native {@code RuntimeException}. */
  public static FunctionValueException runtime(String message) {
    return new FunctionValueException(Kind.RUNTIME, message);
  }

  /** A native {@code OverflowException}. */
  public static FunctionValueException overflow(String message) {
    return new FunctionValueException(Kind.OVERFLOW, message);
  }

  /** The native exception class. */
  public Kind kind() {
    return kind;
  }

  /** The message as the native client reports it. */
  public String nativeMessage() {
    return kind.prefix + getMessage();
  }
}
