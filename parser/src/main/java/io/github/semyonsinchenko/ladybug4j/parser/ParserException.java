package io.github.semyonsinchenko.ladybug4j.parser;

/**
 * A syntax error, reported exactly as native {@code common::ParserException} renders it.
 *
 * <p>{@link #getMessage()} equals the native string byte for byte: {@code "Parser exception: "}
 * followed by the native body, which for positioned errors ends with {@code " (line: L, offset:
 * O)"}, the offending line in quotes, and a caret underline. {@link #line()} and {@link #offset()}
 * are those native coordinates, measured on the input after the native leading-whitespace trim;
 * {@link #span()} locates the offending token on the original input. Errors without a token
 * position (empty input) have line and offset {@code 0} and a {@code null} span.
 */
public final class ParserException extends RuntimeException {

  /** Native {@code ParserException::ERROR_PREFIX}. */
  public static final String ERROR_PREFIX = "Parser exception: ";

  private final String body;
  private final int line;
  private final int offset;
  private final SourceSpan span;

  ParserException(String body, int line, int offset, SourceSpan span) {
    super(ERROR_PREFIX + body);
    this.body = body;
    this.line = line;
    this.offset = offset;
    this.span = span;
  }

  /** The native message without the {@code "Parser exception: "} prefix. */
  public String body() {
    return body;
  }

  /** The native one-based line on the trimmed input, or {@code 0} without a position. */
  public int line() {
    return line;
  }

  /** The native zero-based code-point offset in that line, or {@code 0} without a position. */
  public int offset() {
    return offset;
  }

  /** The offending token on the original input, or {@code null} without a position. */
  public SourceSpan span() {
    return span;
  }
}
