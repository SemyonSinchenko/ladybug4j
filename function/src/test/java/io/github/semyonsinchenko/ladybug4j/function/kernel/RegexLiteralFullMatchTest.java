package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.function.string.RegexFunctions;
import io.github.semyonsinchenko.ladybug4j.re2j.Utf8Matcher;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The byte-level full match of a literal or literal-prefix pattern agrees with the regex machine on
 * every subject, including line terminators, valid multi-byte characters and the invalid sequences
 * the vendored RE2/J decodes leniently (an overlong {@code a} or {@code \n}, a truncated lead byte,
 * a stray continuation byte).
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
    {(byte) 0xC1, (byte) 0xA1},
    {(byte) 0xC0, (byte) 0x8A},
    {(byte) 0xC3},
    {(byte) 0x80},
    {(byte) 0xF0, (byte) 0x80, (byte) 0x80, (byte) 0x8A},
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
  void agreesWithTheRegexMachineOnEverySubject() {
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
      Utf8Matcher machine = Utf8Matcher.compile(pattern);
      for (byte[] subject : subjects) {
        // An offset into a larger segment checks that the shortcut reads from the value's start.
        byte[] padded = new byte[subject.length + 3];
        System.arraycopy(subject, 0, padded, 2, subject.length);
        boolean expected = machine.find(subject, subject.length, 0, true);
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
