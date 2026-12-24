package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.RegexCache;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.re2j.Utf8Matcher;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Native {@code v0.22.1}'s regex functions over the vendored RE2/J: the bodies of {@code
 * RegexDefinitions}. Each value is copied once into the cache's scratch, matched by byte offsets,
 * and its result is written from the value's own segment, so no object is created per value. The
 * loops are ports of native's {@code regexp_*_function.h} and of RE2's {@code Replace}, {@code
 * GlobalReplace} and {@code Rewrite}.
 */
public final class RegexFunctions {

  /** Native's message for a group outside the pattern's groups, an invalid pattern included. */
  public static final String GROUP_OUT_OF_RANGE = "Regex match group index is out of range";

  private RegexFunctions() {}

  /**
   * {@code REGEXP_FULL_MATCH} and {@code =~}: RE2's {@code FullMatch}. A literal pattern, or a
   * literal followed by {@code .*}, is decided from the value's bytes when they are ASCII, and by
   * the regex machine otherwise, with the same result.
   */
  public static boolean fullMatch(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      RegexCache cache) {
    Utf8Matcher matcher = cache.matcher(pattern, patternStart, patternLength, true);
    if (matcher == null) {
      return false;
    }
    if (cache.shortcut() != RegexCache.SHORTCUT_NONE) {
      int decided = cache.literalFullMatch(data, start, length);
      if (decided != RegexCache.UNDECIDED) {
        return decided == 1;
      }
    }
    return matcher.find(cache.subject(data, start, length), length, 0, true);
  }

  /** {@code REGEXP_MATCHES}: RE2's {@code PartialMatch}. */
  public static boolean partialMatch(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      RegexCache cache) {
    Utf8Matcher matcher = cache.matcher(pattern, patternStart, patternLength, true);
    return matcher != null && matcher.find(cache.subject(data, start, length), length, 0, false);
  }

  /**
   * {@code REGEXP_REPLACE}: RE2's {@code Replace}, or {@code GlobalReplace} when {@code global}.
   * {@code cypherEscapes} is false for a pattern that is not a {@code STRING} literal, which native
   * compiles as given; the binder chooses the implementation.
   */
  public static boolean replace(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      MemorySegment rewrite,
      long rewriteStart,
      int rewriteLength,
      boolean cypherEscapes,
      boolean global,
      RegexCache cache,
      ValueWriter out,
      int position) {
    Utf8Matcher matcher = cache.matcher(pattern, patternStart, patternLength, cypherEscapes);
    int groups = matcher == null ? -1 : matcher.groupCount();
    out.beginText();
    // RE2 checks the highest group the rewrite names against the pattern's groups first.
    if (maxSubmatch(rewrite, rewriteStart, rewriteLength) > groups || matcher == null) {
      out.appendBytes(data, start, length);
      out.endText(position);
      return true;
    }
    byte[] subject = cache.subject(data, start, length);
    if (global) {
      globalReplace(
          data, start, length, subject, matcher, rewrite, rewriteStart, rewriteLength, out);
    } else if (!matcher.find(subject, length, 0, false)
        || !validRewrite(rewrite, rewriteStart, rewriteLength)) {
      out.appendBytes(data, start, length);
    } else {
      out.appendBytes(data, start, matcher.start(0));
      appendRewrite(data, start, matcher, rewrite, rewriteStart, rewriteLength, out);
      out.appendBytes(data, start + matcher.end(0), length - matcher.end(0));
    }
    out.endText(position);
    return true;
  }

  /**
   * RE2's {@code GlobalReplace}: every match from the left; an empty match at the end of the
   * previous one is skipped by one UTF-8 character (one byte when it does not decode). A rewrite
   * error ends that match's replacement text, and without any match the value is unchanged.
   */
  private static void globalReplace(
      MemorySegment data,
      long start,
      int length,
      byte[] subject,
      Utf8Matcher matcher,
      MemorySegment rewrite,
      long rewriteStart,
      int rewriteLength,
      ValueWriter out) {
    int p = 0;
    int lastEnd = -1;
    int count = 0;
    while (p <= length && matcher.find(subject, length, p, false)) {
      int matchStart = matcher.start(0);
      int matchEnd = matcher.end(0);
      if (p < matchStart) {
        out.appendBytes(data, start + p, matchStart - p);
      }
      if (matchStart == lastEnd && matchStart == matchEnd) {
        int width = runeWidth(subject, p, length);
        if (p < length) {
          out.appendBytes(data, start + p, Math.min(width, length - p));
        }
        p += width;
        continue;
      }
      appendRewrite(data, start, matcher, rewrite, rewriteStart, rewriteLength, out);
      p = matchEnd;
      lastEnd = p;
      count++;
    }
    if (count == 0) {
      out.discardText();
      out.beginText();
      out.appendBytes(data, start, length);
      return;
    }
    if (p < length) {
      out.appendBytes(data, start + p, length - p);
    }
  }

  /**
   * The bytes RE2's {@code GlobalReplace} skips at {@code p}: one decoded rune when RE2's {@code
   * fullrune} sees enough bytes and {@code chartorune} decodes it, else one byte.
   */
  private static int runeWidth(byte[] subject, int p, int length) {
    int available = Math.min(4, length - p);
    if (available <= 0) {
      return 1;
    }
    int c = subject[p] & 0xFF;
    boolean full =
        c < 0x80 || (available > 1 && c < 0xE0) || (available > 2 && (c < 0xF0 || available > 3));
    if (!full || c < 0x80) {
      return 1;
    }
    int c1 = (subject[p + 1] & 0xFF) ^ 0x80;
    if ((c1 & 0xC0) != 0) {
      return 1;
    }
    if (c < 0xE0) {
      return c >= 0xC0 && (((c << 6) | c1) & 0x7FF) > 0x7F ? 2 : 1;
    }
    int c2 = (subject[p + 2] & 0xFF) ^ 0x80;
    if ((c2 & 0xC0) != 0) {
      return 1;
    }
    if (c < 0xF0) {
      return (((((c << 6) | c1) << 6) | c2) & 0xFFFF) > 0x7FF ? 3 : 1;
    }
    int c3 = (subject[p + 3] & 0xFF) ^ 0x80;
    if ((c3 & 0xC0) != 0 || c >= 0xF8) {
      return 1;
    }
    int rune = (((((((c << 6) | c1) << 6) | c2) << 6) | c3) & 0x1FFFFF);
    // RE2 maps a decoded value past U+10FFFF to the error rune, which skips one byte.
    return rune > 0xFFFF && rune <= 0x10FFFF ? 4 : 1;
  }

  /** RE2's {@code MaxSubmatch}: the highest {@code \n} the rewrite names, 0 without one. */
  private static int maxSubmatch(MemorySegment rewrite, long start, int length) {
    int max = 0;
    long end = start + length;
    for (long i = start; i < end; i++) {
      if (at(rewrite, i) == '\\') {
        i++;
        if (i < end) {
          int c = at(rewrite, i);
          if (c >= '0' && c <= '9') {
            max = Math.max(max, c - '0');
          }
        }
      }
    }
    return max;
  }

  /** Whether RE2's {@code Rewrite} succeeds: every backslash precedes a digit or a backslash. */
  private static boolean validRewrite(MemorySegment rewrite, long start, int length) {
    long end = start + length;
    for (long i = start; i < end; i++) {
      if (at(rewrite, i) == '\\') {
        i++;
        if (i >= end) {
          return false;
        }
        int c = at(rewrite, i);
        if (c != '\\' && (c < '0' || c > '9')) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * RE2's {@code Rewrite}: the rewrite with {@code \n} replaced by group {@code n} of the last
   * match and {@code \\} by a backslash, stopping at the first other backslash sequence.
   */
  private static void appendRewrite(
      MemorySegment data,
      long start,
      Utf8Matcher matcher,
      MemorySegment rewrite,
      long rewriteStart,
      int rewriteLength,
      ValueWriter out) {
    long end = rewriteStart + rewriteLength;
    for (long i = rewriteStart; i < end; i++) {
      byte b = rewrite.get(ValueLayout.JAVA_BYTE, i);
      if (b != '\\') {
        out.appendByte(b);
        continue;
      }
      i++;
      int c = i < end ? at(rewrite, i) : -1;
      if (c >= '0' && c <= '9') {
        int group = c - '0';
        int groupStart = matcher.start(group);
        if (groupStart >= 0) {
          out.appendBytes(data, start + groupStart, matcher.end(group) - groupStart);
        }
      } else if (c == '\\') {
        out.appendByte((byte) '\\');
      } else {
        return;
      }
    }
  }

  /**
   * {@code REGEXP_EXTRACT}: group {@code group} of the leftmost match, the empty string without a
   * match or for a group that did not take part.
   */
  public static boolean extract(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      long group,
      RegexCache cache,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    Utf8Matcher matcher = cache.matcher(pattern, patternStart, patternLength, true);
    if (!validGroup(matcher, group)) {
      errors.fail();
      return false;
    }
    out.beginText();
    if (matcher.find(cache.subject(data, start, length), length, 0, false)) {
      int groupStart = matcher.start((int) group);
      if (groupStart >= 0) {
        out.appendBytes(data, start + groupStart, matcher.end((int) group) - groupStart);
      }
    }
    out.endText(position);
    return true;
  }

  /**
   * {@code REGEXP_EXTRACT_ALL}: group {@code group} of every match from the left; after an empty
   * match the search moves one byte, then past UTF-8 continuation bytes, as native's loop does.
   */
  public static boolean extractAll(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      long group,
      RegexCache cache,
      ListWriter out,
      int position,
      ErrorSink errors) {
    Utf8Matcher matcher = cache.matcher(pattern, patternStart, patternLength, true);
    if (!validGroup(matcher, group)) {
      errors.fail();
      return false;
    }
    byte[] subject = cache.subject(data, start, length);
    int g = (int) group;
    out.begin(position);
    int from = 0;
    while (from <= length && matcher.find(subject, length, from, false)) {
      int consumed = matcher.end(0) - from;
      if (consumed == 0) {
        consumed = 1;
        while (from + consumed < length && (subject[from + consumed] & 0xC0) == 0x80) {
          consumed++;
        }
      }
      from += consumed;
      int groupStart = matcher.start(g);
      if (groupStart >= 0) {
        out.appendText(data, start + groupStart, matcher.end(g) - groupStart);
      } else {
        out.appendText(data, start, 0);
      }
    }
    out.end(position);
    return true;
  }

  /**
   * {@code REGEXP_SPLIT_TO_ARRAY}: the non-empty parts between matches; an empty match moves the
   * search one byte, and the text after the last match is a part when it is not empty.
   */
  public static boolean split(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      RegexCache cache,
      ListWriter out,
      int position) {
    Utf8Matcher matcher = cache.matcher(pattern, patternStart, patternLength, true);
    byte[] subject = cache.subject(data, start, length);
    out.begin(position);
    int from = 0;
    while (from < length) {
      if (matcher == null || !matcher.find(subject, length, from, false)) {
        out.appendText(data, start + from, length - from);
        break;
      }
      int matchStart = matcher.start(0);
      int matchEnd = matcher.end(0);
      if (from < matchStart) {
        out.appendText(data, start + from, matchStart - from);
      }
      from = matchEnd == matchStart ? matchEnd + 1 : matchEnd;
    }
    out.end(position);
    return true;
  }

  /** The failure of {@code REGEXP_EXTRACT} and {@code REGEXP_EXTRACT_ALL}. */
  public static FunctionValueException groupFailure() {
    return FunctionValueException.runtime(GROUP_OUT_OF_RANGE);
  }

  /** Whether {@code group} names group 0 or a capturing group; an invalid pattern has -1 groups. */
  private static boolean validGroup(Utf8Matcher matcher, long group) {
    int groups = matcher == null ? -1 : matcher.groupCount();
    return group >= 0 && group < groups + 1;
  }

  private static int at(MemorySegment segment, long offset) {
    return segment.get(ValueLayout.JAVA_BYTE, offset) & 0xFF;
  }
}
