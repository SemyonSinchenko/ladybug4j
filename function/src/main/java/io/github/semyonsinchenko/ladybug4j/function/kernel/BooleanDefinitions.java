package io.github.semyonsinchenko.ladybug4j.function.kernel;

/** The per-value three-valued conjunction over the two input values. */
public final class BooleanDefinitions {

  private BooleanDefinitions() {}

  public static boolean and(boolean left, boolean right) {
    return left & right;
  }
}
