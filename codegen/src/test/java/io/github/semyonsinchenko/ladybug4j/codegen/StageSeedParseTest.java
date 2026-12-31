package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.StringReader;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The shipped seed's text form: sorted lowercase hex digests and comment lines. */
class StageSeedParseTest {

  private static Set<String> parse(String text) throws Exception {
    return StageSeed.parse(new BufferedReader(new StringReader(text)));
  }

  @Test
  void commentsAndSortedDigestsParse() throws Exception {
    String a = "0".repeat(64);
    String b = "a".repeat(64);
    assertEquals(Set.of(a, b), parse("# header\n" + a + "\n\n" + b + "\n"));
  }

  @Test
  void malformedOrUnsortedSeedsFail() {
    String a = "0".repeat(64);
    String b = "a".repeat(64);
    assertThrows(IllegalStateException.class, () -> parse(b + "\n" + a + "\n"));
    assertThrows(IllegalStateException.class, () -> parse(a + "\n" + a + "\n"));
    assertThrows(IllegalStateException.class, () -> parse("A".repeat(64) + "\n"));
    assertThrows(IllegalStateException.class, () -> parse("0".repeat(63) + "\n"));
  }

  @Test
  void theShippedSeedLoads() {
    assertTrue(StageSeed.size() > 0, "the codegen module ships its seed");
  }
}
