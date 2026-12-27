package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.function.string.RegexFunctions;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.safere.Pattern;

/**
 * The byte-level full match of a literal or literal-prefix pattern agrees with SafeRE's matcher
 * over the decoded text on every subject, including the ASCII line terminators {@code \n} and
 * {@code \r}, the other {@code java.util.regex} line terminators and other multi-byte characters.
 */
class RegexLiteralFullMatchTest {

  private static final byte[][] PIECES = {
    bytes("a"),
    bytes("b"),
    bytes("c"),
    bytes(" "),
    bytes("\n"),
    bytes("\r"),
    bytes("é"),
    bytes("\u0085"),
    bytes("\u2028"),
    bytes("\uD83D\uDE00"),
  };

  @Test
  void classifiesOnlyLiteralsAndLiteralPrefixes() {
    assertEquals(RegexCache.SHORTCUT_PREFIX_ANY, shortcutOf("a.*"));
    assertEquals(RegexCache.SHORTCUT_PREFIX_ANY, shortcutOf(".*"));
    assertEquals(RegexCache.SHORTCUT_PREFIX_ANY, shortcutOf("ab c-#.*"));
    assertEquals(RegexCache.SHORTCUT_LITERAL, shortcutOf("abc"));
    assertEquals(RegexCache.SHORTCUT_LITERAL, shortcutOf(""));
    assertEquals(RegexCache.SHORTCUT_NONE, shortcutOf("a\\.*"));
    assertEquals(RegexCache.SHORTCUT_NONE, shortcutOf("a.+"));
    assertEquals(RegexCache.SHORTCUT_NONE, shortcutOf("(?s)a.*"));
    assertEquals(RegexCache.SHORTCUT_NONE, shortcutOf("é.*"));
    assertEquals(RegexCache.SHORTCUT_NONE, shortcutOf("a[b].*"));
    assertEquals(RegexCache.SHORTCUT_NONE, shortcutOf("a.*b"));
    assertEquals(RegexCache.SHORTCUT_NONE, shortcutOf("a\t.*"));
    assertEquals(RegexCache.SHORTCUT_NONE, shortcutOf("a("));
  }

  @Test
  void agreesWithTheRegexEngineOnEverySubject() {
    List<String> patterns = List.of("a.*", "abc", "ab", ".*", "", "a", "b c.*", "aé.*");
    Random random = new Random(99);
    List<byte[]> subjects = new ArrayList<>();
    for (int i = 0; i < 20_000; i++) {
      int pieces = random.nextInt(7);
      byte[] subject = new byte[0];
      for (int p = 0; p < pieces; p++) {
        byte[] piece = PIECES[random.nextInt(PIECES.length)];
        byte[] grown = new byte[subject.length + piece.length];
        System.arraycopy(subject, 0, grown, 0, subject.length);
        System.arraycopy(piece, 0, grown, subject.length, piece.length);
        subject = grown;
      }
      subjects.add(subject);
    }
    subjects.add(bytes("abc"));
    subjects.add(bytes("a\nb"));
    subjects.add(bytes("b c\r"));
    for (String pattern : patterns) {
      MemorySegment patternSegment = MemorySegment.ofArray(bytes(pattern));
      RegexCache cache = new RegexCache();
      Pattern compiled = Pattern.compile(pattern);
      for (byte[] subject : subjects) {
        // An offset into a larger segment checks that the shortcut reads from the value's start.
        byte[] padded = new byte[subject.length + 3];
        System.arraycopy(subject, 0, padded, 2, subject.length);
        boolean expected = compiled.matcher(new String(subject, StandardCharsets.UTF_8)).matches();
        boolean actual =
            RegexFunctions.fullMatch(
                MemorySegment.ofArray(padded),
                2,
                subject.length,
                patternSegment,
                0,
                (int) patternSegment.byteSize(),
                cache);
        assertEquals(expected, actual, () -> pattern + " on " + hex(subject));
      }
    }
  }

  private static int shortcutOf(String pattern) {
    RegexCache cache = new RegexCache();
    MemorySegment segment = MemorySegment.ofArray(bytes(pattern));
    cache.matcher(segment, 0, (int) segment.byteSize(), true);
    return cache.shortcut();
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static String hex(byte[] bytes) {
    StringBuilder text = new StringBuilder();
    for (byte b : bytes) {
      text.append(String.format("%02x ", b & 0xFF));
    }
    return text.toString();
  }
}
