package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;

/**
 * Port of native {@code Transformer::transformStringLiteral} at {@code v0.22.1}.
 *
 * <p>The lexer admits only the escapes handled here. {@code \xHH} is kept verbatim, as native does;
 * {@code \\uHHHH} and {@code \\UHHHHHHHH} become the code point. Native works on UTF-8 bytes, but
 * every escape is ASCII, so walking UTF-16 chars yields the same string.
 */
final class StringLiterals {

  private StringLiterals() {}

  /**
   * Unescapes a {@code StringLiteral} token, including its surrounding quotes.
   *
   * @param span the literal on the original input, reported if an escape is rejected
   * @throws UnsupportedSyntaxException with {@link UnsupportedSyntax#INVALID_UNICODE_ESCAPE} for a
   *     {@code \\u}/{@code \\U} escape that is not a Unicode scalar value
   */
  static String unescape(String token, SourceSpan span) {
    String content = token.substring(1, token.length() - 1);
    StringBuilder result = new StringBuilder(content.length());
    for (int i = 0; i < content.length(); i++) {
      char c = content.charAt(i);
      if (c != '\\' || i + 1 >= content.length()) {
        result.append(c);
        continue;
      }
      char next = content.charAt(i + 1);
      switch (next) {
        case '\\', '\'', '"' -> {
          result.append(next);
          i++;
        }
        case 'b', 'B' -> {
          result.append('\b');
          i++;
        }
        case 'f', 'F' -> {
          result.append('\f');
          i++;
        }
        case 'n', 'N' -> {
          result.append('\n');
          i++;
        }
        case 'r', 'R' -> {
          result.append('\r');
          i++;
        }
        case 't', 'T' -> {
          result.append('\t');
          i++;
        }
        case 'x', 'X' -> {
          result.append(content, i, i + 4);
          i += 3;
        }
        case 'u', 'U' -> {
          // Native reads 8 digits after any 'U' although the lexer also admits \U with 4.
          int hexDigits = next == 'u' ? 4 : 8;
          int codePoint = codePoint(content, i + 2, hexDigits);
          if (codePoint < 0) {
            throw new UnsupportedSyntaxException(UnsupportedSyntax.INVALID_UNICODE_ESCAPE, span);
          }
          result.appendCodePoint(codePoint);
          i += 1 + hexDigits;
        }
        default -> throw new IllegalStateException("lexer admitted an unknown escape in " + token);
      }
    }
    return result.toString();
  }

  /**
   * The scalar value of {@code hexDigits} ASCII hex digits at {@code start}, or {@code -1} when
   * they are missing, not hex, a surrogate, or beyond U+10FFFF.
   */
  private static int codePoint(String content, int start, int hexDigits) {
    if (start + hexDigits > content.length()) {
      return -1;
    }
    int value = 0;
    for (int i = start; i < start + hexDigits; i++) {
      int digit = hexDigit(content.charAt(i));
      if (digit < 0) {
        return -1;
      }
      value = (value << 4) | digit;
      if (value > Character.MAX_CODE_POINT) {
        return -1;
      }
    }
    boolean surrogate = value >= Character.MIN_SURROGATE && value <= Character.MAX_SURROGATE;
    return surrogate ? -1 : value;
  }

  private static int hexDigit(char c) {
    if (c >= '0' && c <= '9') {
      return c - '0';
    } else if (c >= 'a' && c <= 'f') {
      return c - 'a' + 10;
    } else if (c >= 'A' && c <= 'F') {
      return c - 'A' + 10;
    }
    return -1;
  }
}
