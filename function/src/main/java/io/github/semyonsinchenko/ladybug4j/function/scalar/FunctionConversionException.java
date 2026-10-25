package io.github.semyonsinchenko.ladybug4j.function.scalar;

/**
 * A native {@code ConversionException} raised while evaluating a function, such as an unparsable
 * date string. The message is the native text without the {@code Conversion exception: } prefix;
 * {@link #nativeMessage()} adds it as the native client reports it.
 */
public final class FunctionConversionException extends RuntimeException {

  public FunctionConversionException(String message) {
    super(message);
  }

  /** The message as the native client reports it. */
  public String nativeMessage() {
    return "Conversion exception: " + getMessage();
  }
}
