package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.re2j.PatternSyntaxException;
import io.github.semyonsinchenko.ladybug4j.re2j.Utf8Matcher;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;

/**
 * The last compiled regex pattern of one evaluator, and the scratch its matches read, as native's
 * {@code RegexpBindData::getRegex}: a constant pattern compiles once, a pattern column compiles
 * only when its text changes from the previous row, and an invalid pattern is cached too (it never
 * matches and has -1 groups, as native RE2 reports).
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), one per evaluator. Not thread-safe.
 */
public final class RegexCache {

  private byte[] patternBytes = new byte[0];
  private boolean compiled;
  private boolean cypherEscapes;
  private Utf8Matcher matcher;
  private byte[] subject = new byte[128];

  /**
   * The matcher of the pattern at {@code [start, start + length)} of {@code data}, or {@code null}
   * when RE2/J rejects it. With {@code cypherEscapes}, every pair of backslashes becomes one before
   * compiling (native {@code parseCypherPattern}).
   */
  public Utf8Matcher matcher(MemorySegment data, long start, int length, boolean cypherEscapes) {
    if (compiled && this.cypherEscapes == cypherEscapes && same(data, start, length)) {
      return matcher;
    }
    patternBytes = new byte[length];
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, start, patternBytes, 0, length);
    this.cypherEscapes = cypherEscapes;
    compiled = true;
    try {
      matcher = Utf8Matcher.compile(source(patternBytes, cypherEscapes));
    } catch (PatternSyntaxException invalid) {
      matcher = null;
    }
    return matcher;
  }

  /**
   * The bytes at {@code [start, start + length)} of {@code data}, copied to scratch that the next
   * call overwrites; the scratch may be longer than {@code length}.
   */
  public byte[] subject(MemorySegment data, long start, int length) {
    if (subject.length < length) {
      subject =
          new byte[Math.max(length, (int) Math.min(Integer.MAX_VALUE - 16L, subject.length * 2L))];
    }
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, start, subject, 0, length);
    return subject;
  }

  /** The pattern text: the bytes, with each pair of backslashes made one when asked. */
  private static String source(byte[] bytes, boolean cypherEscapes) {
    if (!cypherEscapes) {
      return new String(bytes, StandardCharsets.UTF_8);
    }
    byte[] collapsed = new byte[bytes.length];
    int length = 0;
    for (int i = 0; i < bytes.length; i++) {
      collapsed[length++] = bytes[i];
      if (bytes[i] == '\\' && i + 1 < bytes.length && bytes[i + 1] == '\\') {
        i++;
      }
    }
    return new String(collapsed, 0, length, StandardCharsets.UTF_8);
  }

  private boolean same(MemorySegment data, long start, int length) {
    if (length != patternBytes.length) {
      return false;
    }
    for (int i = 0; i < length; i++) {
      if (data.get(ValueLayout.JAVA_BYTE, start + i) != patternBytes[i]) {
        return false;
      }
    }
    return true;
  }
}
