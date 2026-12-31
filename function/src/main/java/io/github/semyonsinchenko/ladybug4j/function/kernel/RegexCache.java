package io.github.semyonsinchenko.ladybug4j.function.kernel;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.regex.PatternSyntaxException;
import org.safere.Pattern;
import org.safere.Utf8Input;
import org.safere.Utf8Matcher;

/**
 * The last compiled regex pattern of one evaluator, and the scratch its matches read, as native's
 * {@code RegexpBindData::getRegex}: a constant pattern compiles once, a pattern column compiles
 * only when its text changes from the previous row, and an invalid pattern is cached too (it never
 * matches and has -1 groups, as native reports). Patterns use the {@code java.util.regex} syntax of
 * SafeRE; one matcher per compiled pattern is re-targeted at each value's bytes ({@link #bind}), so
 * matching allocates no matcher or input per value.
 *
 * <p>A pattern that is a literal, or a literal followed by {@code .*}, also gets a byte-level
 * full-match test ({@link #literalFullMatch}) that decides ASCII subjects without the regex
 * machine.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), one per evaluator. Not thread-safe.
 */
public final class RegexCache {

  private byte[] patternBytes = new byte[0];
  private boolean compiled;
  private Utf8Matcher matcher;
  private byte[] subject = new byte[128];

  private static final byte[] NO_INPUT = new byte[0];

  /** The full-match shortcut of the compiled pattern: one of the {@code SHORTCUT_} values. */
  private int shortcut;

  /** The literal of {@link #SHORTCUT_LITERAL} or the prefix of {@link #SHORTCUT_PREFIX_ANY}. */
  private byte[] literal = new byte[0];

  /** The pattern has no full-match shortcut. */
  public static final int SHORTCUT_NONE = 0;

  /** The pattern is a literal of printable ASCII characters that are not metacharacters. */
  public static final int SHORTCUT_LITERAL = 1;

  /** The pattern is such a literal (possibly empty) followed by {@code .*}. */
  public static final int SHORTCUT_PREFIX_ANY = 2;

  /** {@link #literalFullMatch} could not decide: the subject has a byte outside ASCII. */
  public static final int UNDECIDED = -1;

  /**
   * The matcher of the pattern at {@code [start, start + length)} of {@code data}, or {@code null}
   * when SafeRE rejects it. The pattern text compiles as given: a literal pattern was unescaped
   * once by the parser, like every string literal, and a parameter or row pattern is used as stored
   * (beyond native {@code v0.22.1}, which halves backslash pairs once more, upstream #1248). Before
   * each value the caller binds the matcher to it with {@link #bind}.
   */
  public Utf8Matcher matcher(MemorySegment data, long start, int length) {
    if (compiled && same(data, start, length)) {
      return matcher;
    }
    patternBytes = new byte[length];
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, start, patternBytes, 0, length);
    compiled = true;
    String source = new String(patternBytes, StandardCharsets.UTF_8);
    try {
      matcher = Pattern.compile(source).matcher(Utf8Input.trusted(NO_INPUT));
    } catch (PatternSyntaxException invalid) {
      matcher = null;
    }
    classify(matcher == null ? null : source);
    return matcher;
  }

  /**
   * The full-match shortcut of the pattern {@link #matcher} returned last: {@link #SHORTCUT_NONE},
   * {@link #SHORTCUT_LITERAL} or {@link #SHORTCUT_PREFIX_ANY}.
   */
  public int shortcut() {
    return shortcut;
  }

  /**
   * Whether the value at {@code [start, start + length)} of {@code data} fully matches the last
   * pattern, decided from bytes for a pattern with a shortcut: 1 for a match, 0 for none, {@link
   * #UNDECIDED} when a byte outside ASCII is reached before the answer is known; the caller then
   * runs the regex engine. Within ASCII the answer is the engine's: each byte is one character, a
   * literal character matches only itself, and {@code .} matches every character except the line
   * terminators {@code \n} and {@code \r} ({@code java.util.regex} without {@code DOTALL} or {@code
   * UNIX_LINES}; its other terminators are outside ASCII).
   */
  public int literalFullMatch(MemorySegment data, long start, int length) {
    byte[] prefix = literal;
    int prefixLength = prefix.length;
    if (length < prefixLength) {
      // Decoding never yields more runes than bytes, so a shorter value cannot spell the literal.
      return 0;
    }
    for (int i = 0; i < prefixLength; i++) {
      byte b = data.get(ValueLayout.JAVA_BYTE, start + i);
      if (b < 0) {
        return UNDECIDED;
      }
      if (b != prefix[i]) {
        return 0;
      }
    }
    if (shortcut == SHORTCUT_LITERAL) {
      if (length == prefixLength) {
        return 1;
      }
      return data.get(ValueLayout.JAVA_BYTE, start + prefixLength) < 0 ? UNDECIDED : 0;
    }
    for (int i = prefixLength; i < length; i++) {
      byte b = data.get(ValueLayout.JAVA_BYTE, start + i);
      if (b < 0) {
        return UNDECIDED;
      }
      if (b == '\n' || b == '\r') {
        return 0;
      }
    }
    return 1;
  }

  /** Sets the shortcut and literal of a compiled pattern's source, none for an invalid one. */
  private void classify(String source) {
    shortcut = SHORTCUT_NONE;
    literal = new byte[0];
    if (source == null) {
      return;
    }
    int literalEnd = source.length();
    int kind = SHORTCUT_LITERAL;
    if (source.endsWith(".*")) {
      literalEnd -= 2;
      kind = SHORTCUT_PREFIX_ANY;
    }
    byte[] bytes = new byte[literalEnd];
    for (int i = 0; i < literalEnd; i++) {
      char c = source.charAt(i);
      if (c < 0x20 || c > 0x7E || "\\.+*?()|[]{}^$".indexOf(c) >= 0) {
        return;
      }
      bytes[i] = (byte) c;
    }
    shortcut = kind;
    literal = bytes;
  }

  /**
   * Copies the value at {@code [start, start + length)} of {@code data} to scratch and re-targets
   * {@code matcher} at it, returning the scratch: the next call overwrites it, and it may be longer
   * than {@code length}. Values are validated UTF-8, so the matcher trusts them.
   */
  public byte[] bind(Utf8Matcher matcher, MemorySegment data, long start, int length) {
    byte[] bytes = subject(data, start, length);
    matcher.resetTrusted(bytes, 0, length);
    return bytes;
  }

  private byte[] subject(MemorySegment data, long start, int length) {
    if (subject.length < length) {
      subject =
          new byte[Math.max(length, (int) Math.min(Integer.MAX_VALUE - 16L, subject.length * 2L))];
    }
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, start, subject, 0, length);
    return subject;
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
