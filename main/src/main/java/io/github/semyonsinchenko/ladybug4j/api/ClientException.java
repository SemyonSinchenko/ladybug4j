package io.github.semyonsinchenko.ladybug4j.api;

/**
 * The only exception a {@link ClientSession} method throws. It carries a stable {@link #code()}
 * from {@link ClientErrorCodes} or an existing stable diagnostic identifier, a message, and a
 * source span in code points on the original query, or {@code -1} for both ends when the failure
 * has no position.
 *
 * <p>It never carries a cause, so no Java object of another type crosses the client boundary; an
 * internal failure's original type and message are part of the message instead. A failure while the
 * query ran keeps what caused it as a second code, {@link #causeCode()}, so a client can tell a
 * value error from an engine failure.
 */
public final class ClientException extends RuntimeException {

  private final String code;
  private final int spanStart;
  private final int spanEnd;
  private final String causeCode;

  public ClientException(String code, String message, int spanStart, int spanEnd) {
    this(code, code, message, spanStart, spanEnd);
  }

  /**
   * A failure whose cause has its own code {@code causeCode}, such as {@link
   * ClientErrorCodes#VALUE_OVERFLOW} under {@code LBJ-processor-execution-failed}.
   */
  public ClientException(String code, String causeCode, String message) {
    this(code, causeCode, message, -1, -1);
  }

  private ClientException(
      String code, String causeCode, String message, int spanStart, int spanEnd) {
    super(message, null, false, true);
    if (causeCode == null || causeCode.isBlank()) {
      throw new IllegalArgumentException("client error cause code");
    }
    this.causeCode = causeCode;
    if (code == null || code.isBlank()) {
      throw new IllegalArgumentException("client error code");
    }
    if ((spanStart == -1) != (spanEnd == -1) || spanStart < -1 || spanEnd < spanStart) {
      throw new IllegalArgumentException("invalid client error span " + spanStart + ".." + spanEnd);
    }
    this.code = code;
    this.spanStart = spanStart;
    this.spanEnd = spanEnd;
  }

  /** A failure without a source position. */
  public ClientException(String code, String message) {
    this(code, message, -1, -1);
  }

  /** The stable error code. */
  public String code() {
    return code;
  }

  /**
   * The stable class of what caused the failure: {@link ClientErrorCodes#UNSUPPORTED} for an
   * unsupported feature, also one met while the query ran, one of the {@code VALUE_} codes of
   * {@link ClientErrorCodes} for a value error while it ran, and {@link #code()} otherwise.
   */
  public String causeCode() {
    return causeCode;
  }

  /** The first code point of the offending text on the original query, or {@code -1}. */
  public int spanStart() {
    return spanStart;
  }

  /** The code point after the offending text on the original query, or {@code -1}. */
  public int spanEnd() {
    return spanEnd;
  }
}
