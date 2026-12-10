package io.github.semyonsinchenko.ladybug4j.re2j;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** The Ladybug4j matcher over a reused byte array (re2j/provenance.yaml). */
class Utf8MatcherTest {

  private static byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void findsGroupsAsByteOffsets() {
    Utf8Matcher matcher = Utf8Matcher.compile("(é+)(x)?");
    byte[] bytes = utf8("aéé b");
    assertTrue(matcher.find(bytes, bytes.length, 0, false));
    assertEquals(2, matcher.groupCount());
    assertEquals(1, matcher.start(0));
    assertEquals(5, matcher.end(0));
    assertEquals(1, matcher.start(1));
    assertEquals(-1, matcher.start(2));
  }

  @Test
  void anchorsBothEndsForAFullMatch() {
    Utf8Matcher matcher = Utf8Matcher.compile("a|ab");
    byte[] bytes = utf8("ab");
    assertTrue(matcher.find(bytes, 2, 0, true));
    assertEquals(2, matcher.end(0));
    assertFalse(Utf8Matcher.compile("a").find(bytes, 2, 0, true));
  }

  @Test
  void searchesFromAnOffsetWithTheTextBeforeAsContext() {
    Utf8Matcher matcher = Utf8Matcher.compile("\\bb");
    byte[] bytes = utf8("ab b");
    assertTrue(matcher.find(bytes, 4, 1, false));
    assertEquals(3, matcher.start(0));
    assertFalse(Utf8Matcher.compile("^b").find(bytes, 4, 3, false));
  }

  @Test
  void ignoresBytesPastTheLengthOfAReusedArray() {
    Utf8Matcher matcher = Utf8Matcher.compile("abc");
    byte[] scratch = Arrays.copyOf(utf8("xxabc"), 64);
    assertFalse(matcher.find(scratch, 2, 0, false), "the literal prefix lies past the length");
    assertFalse(Utf8Matcher.compile("x$").find(utf8("xa"), 2, 0, false));
    assertTrue(Utf8Matcher.compile("x$").find(utf8("xa"), 1, 0, false));
    assertTrue(matcher.find(scratch, 5, 0, false));
    assertEquals(2, matcher.start(0));
  }

  @Test
  void rejectsInvalidPatternsAndRanges() {
    assertThrows(PatternSyntaxException.class, () -> Utf8Matcher.compile("("));
    Utf8Matcher matcher = Utf8Matcher.compile("a");
    assertThrows(IndexOutOfBoundsException.class, () -> matcher.find(new byte[2], 3, 0, false));
    assertThrows(IndexOutOfBoundsException.class, () -> matcher.find(new byte[2], 1, 2, false));
  }
}
