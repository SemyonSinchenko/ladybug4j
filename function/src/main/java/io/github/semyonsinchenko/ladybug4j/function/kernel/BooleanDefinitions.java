package io.github.semyonsinchenko.ladybug4j.function.kernel;

/**
 * The per-value Boolean definitions: the three-valued conjunction and disjunction over the two
 * input values, and the negation of a valid operand ({@code NOT} propagates null).
 */
public final class BooleanDefinitions {

  private BooleanDefinitions() {}

  public static boolean and(boolean left, boolean right) {
    return left & right;
  }

  public static boolean or(boolean left, boolean right) {
    return left | right;
  }

  public static boolean not(boolean operand) {
    return !operand;
  }
}
