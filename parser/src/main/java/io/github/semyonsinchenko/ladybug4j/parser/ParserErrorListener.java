package io.github.semyonsinchenko.ladybug4j.parser;

import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;

/**
 * Port of native {@code parser_error_listener.cpp}: the first reported error aborts parsing with
 * the native message, offending line, and caret underline.
 *
 * <p>The grammar's catch-all {@code Unknown} token keeps the lexer from reporting errors, so every
 * report comes from the parser with an offending token.
 */
final class ParserErrorListener extends BaseErrorListener {

  private final InputPositions positions;

  ParserErrorListener(InputPositions positions) {
    this.positions = positions;
  }

  @Override
  public void syntaxError(
      Recognizer<?, ?> recognizer,
      Object offendingSymbol,
      int line,
      int charPositionInLine,
      String message,
      RecognitionException exception) {
    if (!(offendingSymbol instanceof Token offendingToken)) {
      throw new IllegalStateException("syntax error without an offending token: " + message);
    }
    String body =
        message
            + " (line: "
            + line
            + ", offset: "
            + charPositionInLine
            + ")\n"
            + underlinedErrorLine(offendingToken, line, charPositionInLine);
    throw new ParserException(body, line, charPositionInLine, positions.span(offendingToken));
  }

  /**
   * Native {@code formatUnderLineError}: the input line in quotes, then one space, {@code
   * charPositionInLine} spaces, and one caret per code point of the offending token (none for EOF).
   */
  private String underlinedErrorLine(Token offendingToken, int line, int charPositionInLine) {
    String errorLine = lineOf(positions.trimmed(), line);
    StringBuilder underline = new StringBuilder(" ");
    underline.repeat(' ', charPositionInLine);
    for (int i = offendingToken.getStartIndex(); i <= offendingToken.getStopIndex(); i++) {
      underline.append('^');
    }
    return "\"" + errorLine + "\"\n" + underline;
  }

  /** Line {@code line} (one-based) of {@code input} split on {@code '\n'}, keeping empty lines. */
  private static String lineOf(String input, int line) {
    int start = 0;
    for (int current = 1; current < line; current++) {
      int newline = input.indexOf('\n', start);
      if (newline < 0) {
        throw new IllegalStateException("error line " + line + " is beyond the input");
      }
      start = newline + 1;
    }
    int end = input.indexOf('\n', start);
    return input.substring(start, end < 0 ? input.length() : end);
  }
}
