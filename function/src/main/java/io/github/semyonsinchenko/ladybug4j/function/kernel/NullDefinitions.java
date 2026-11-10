package io.github.semyonsinchenko.ladybug4j.function.kernel;

/**
 * The per-value null tests: their argument is the input's validity, so the result is always valid.
 */
public final class NullDefinitions {

  private NullDefinitions() {}

  public static boolean isNotNull(boolean valid) {
    return valid;
  }

  public static boolean isNull(boolean valid) {
    return !valid;
  }
}
