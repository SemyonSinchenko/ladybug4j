package io.github.semyonsinchenko.ladybug4j.common.testing;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compares an error with a native-captured error by outcome, not by wording (test-policy
 * "Open-question categories of the semantic oracle area"): the same category, which is the text
 * before the first {@code ": "} of a native message such as {@code Overflow exception}, and every
 * quoted fragment of the native message, which names the offending value or text, somewhere in the
 * actual message.
 */
public final class NativeErrors {

  private static final Pattern QUOTED = Pattern.compile("\"([^\"]+)\"|'([^']+)'");

  private NativeErrors() {}

  /** The category of {@code message}: its text before the first {@code ": "}, or all of it. */
  public static String category(String message) {
    int colon = message.indexOf(": ");
    return colon < 0 ? message : message.substring(0, colon);
  }

  /** The quoted fragments of {@code message}, in order. */
  public static List<String> quotedFragments(String message) {
    List<String> fragments = new ArrayList<>();
    Matcher matcher = QUOTED.matcher(message);
    while (matcher.find()) {
      fragments.add(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
    }
    return fragments;
  }

  /**
   * Fails unless {@code actual} has the category of {@code expectedNative} and contains each of its
   * quoted fragments; {@code context} names the case in the failure.
   */
  public static void assertSameOutcome(String expectedNative, String actual, String context) {
    if (actual == null) {
      throw new AssertionError(context + ": no message, expected the outcome of " + expectedNative);
    }
    if (!category(expectedNative).equals(category(actual))) {
      throw new AssertionError(
          context + ": category of '" + actual + "' differs from native '" + expectedNative + "'");
    }
    for (String fragment : quotedFragments(expectedNative)) {
      if (!actual.contains(fragment)) {
        throw new AssertionError(
            context
                + ": '"
                + actual
                + "' does not name '"
                + fragment
                + "' (native '"
                + expectedNative
                + "')");
      }
    }
  }

  /** {@link #assertSameOutcome(String, String, String)} without a context. */
  public static void assertSameOutcome(String expectedNative, String actual) {
    assertSameOutcome(expectedNative, actual, "error");
  }
}
