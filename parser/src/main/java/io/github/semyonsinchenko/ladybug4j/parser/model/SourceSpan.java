package io.github.semyonsinchenko.ladybug4j.parser.model;

/**
 * A source range on the original, untrimmed query text.
 *
 * <p>Offsets count Unicode code points (not UTF-16 chars or UTF-8 bytes), as ANTLR's code-point
 * char stream does; {@code endOffset} is exclusive. {@code line} is one-based and {@code column} is
 * the zero-based code-point position of {@code startOffset} within that line. Lines are separated
 * by {@code '\n'} only. Native diagnostics report positions on the trimmed input instead; see
 * {@link ParserException}.
 */
public record SourceSpan(int startOffset, int endOffset, int line, int column) {

  public SourceSpan {
    if (startOffset < 0 || endOffset < startOffset || line < 1 || column < 0) {
      throw new IllegalArgumentException(
          "invalid source span " + startOffset + ".." + endOffset + " at " + line + ":" + column);
    }
  }

  /** The span from the start of {@code first} to the end of {@code last}. */
  public static SourceSpan cover(SourceSpan first, SourceSpan last) {
    return new SourceSpan(first.startOffset, last.endOffset, first.line, first.column);
  }

  /** The covered code points of {@code text}, which must be the original query text. */
  public String textOf(String text) {
    return text.substring(
        text.offsetByCodePoints(0, startOffset), text.offsetByCodePoints(0, endOffset));
  }
}
