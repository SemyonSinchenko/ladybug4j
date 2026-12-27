package io.github.semyonsinchenko.ladybug4j.function.kernel;

/** Constant tables of the numeric definitions; allocates nothing per call. */
public final class MathTables {

  private static final long[] FACTORIALS = factorials();

  private MathTables() {}

  /** {@code n!} for {@code 0 <= n <= 20}, 1 below 0; 1 above 20, which the caller reports. */
  public static long factorial(long n) {
    return n >= 0 && n <= 20 ? FACTORIALS[(int) n] : 1L;
  }

  private static long[] factorials() {
    long[] values = new long[21];
    values[0] = 1;
    for (int i = 1; i < values.length; i++) {
      values[i] = values[i - 1] * i;
    }
    return values;
  }
}
