package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;

/**
 * Maps token positions on the trimmed input that ANTLR sees back to the original query text.
 *
 * <p>The native trim removes only ASCII whitespace, so the removed prefix has as many code points
 * as UTF-16 chars. ANTLR counts lines by {@code '\n'} and columns in code points on both the C++
 * and the Java runtime.
 */
final class InputPositions {

  private final String original;
  private final int prefixCodePoints;
  private final int prefixNewlines;
  private final int prefixLastLineColumn;

  private InputPositions(String original, int prefixLength) {
    this.original = original;
    this.prefixCodePoints = prefixLength;
    int newlines = 0;
    int lastLineStart = 0;
    for (int i = 0; i < prefixLength; i++) {
      if (original.charAt(i) == '\n') {
        newlines++;
        lastLineStart = i + 1;
      }
    }
    this.prefixNewlines = newlines;
    this.prefixLastLineColumn = prefixLength - lastLineStart;
  }

  /**
   * Native {@code StringUtils::ltrim} (C-locale {@code isspace}) followed by {@code ltrimNewlines};
   * the second step can no longer remove anything but is kept for parity.
   */
  static InputPositions trim(String original) {
    int start = 0;
    while (start < original.length() && isCSpace(original.charAt(start))) {
      start++;
    }
    while (start < original.length()
        && (original.charAt(start) == '\n' || original.charAt(start) == '\r')) {
      start++;
    }
    return new InputPositions(original, start);
  }

  private static boolean isCSpace(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == 0x0B || c == '\f' || c == '\r';
  }

  /** The text the native parser lexes. */
  String trimmed() {
    return original.substring(prefixCodePoints);
  }

  String original() {
    return original;
  }

  /** The span of one token; an EOF token yields an empty span at its position. */
  SourceSpan span(Token token) {
    return span(token, token);
  }

  SourceSpan span(ParserRuleContext context) {
    return span(context.getStart(), context.getStop());
  }

  SourceSpan span(Token start, Token stop) {
    int startOffset = prefixCodePoints + start.getStartIndex();
    int endOffset = Math.max(startOffset, prefixCodePoints + stop.getStopIndex() + 1);
    int line = start.getLine();
    int column = start.getCharPositionInLine();
    return new SourceSpan(
        startOffset,
        endOffset,
        prefixNewlines + line,
        line == 1 ? prefixLastLineColumn + column : column);
  }
}
