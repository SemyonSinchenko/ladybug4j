package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * {@code INT128} {@code /} and {@code %} ({@code operation}) over 1024 rows of signed operands, as
 * the carrying definition ({@code wide}, one division per row, the low word carried by the sink)
 * against a Low and High pair ({@code pair}, each word running its own division, as the definitions
 * did before they carried the low word) and the low word alone ({@code lowOnly}, the one-division
 * floor), for divisors below 2^64 ({@code narrow}) and above ({@code wide}). A smoke measurement,
 * not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class Int128DividePairBenchmark {

  private static final int ROWS = 1024;

  @Param({"narrow", "wide"})
  public String divisor;

  @Param({"divide", "modulo"})
  public String operation;

  private final long[] leftLow = new long[ROWS];
  private final long[] leftHigh = new long[ROWS];
  private final long[] rightLow = new long[ROWS];
  private final long[] rightHigh = new long[ROWS];
  private final long[] out = new long[2 * ROWS];
  private final ErrorSink errors = new ErrorSink();
  private boolean divide;

  @Setup(Level.Trial)
  public void open() {
    SplittableRandom random = new SplittableRandom(514);
    for (int i = 0; i < ROWS; i++) {
      leftLow[i] = random.nextLong();
      leftHigh[i] = random.nextLong() >> 2;
      rightLow[i] = random.nextLong() | 1;
      rightHigh[i] =
          divisor.equals("narrow")
              ? (random.nextBoolean() ? 0 : -1)
              : (random.nextLong() >> 20) | 1;
    }
    divide = operation.equals("divide");
  }

  @Benchmark
  public long[] wide() {
    return divide ? divideWide() : moduloWide();
  }

  @Benchmark
  public long[] pair() {
    return divide ? dividePair() : moduloPair();
  }

  @Benchmark
  public long[] lowOnly() {
    if (divide) {
      for (int i = 0; i < ROWS; i++) {
        out[2 * i] = Int128Math.divideLow(leftLow[i], leftHigh[i], rightLow[i], rightHigh[i]);
      }
    } else {
      for (int i = 0; i < ROWS; i++) {
        out[2 * i] = Int128Math.remainderLow(leftLow[i], leftHigh[i], rightLow[i], rightHigh[i]);
      }
    }
    return out;
  }

  private long[] divideWide() {
    for (int i = 0; i < ROWS; i++) {
      out[2 * i + 1] =
          Int128Definitions.divideInt128Wide(
              leftLow[i], leftHigh[i], rightLow[i], rightHigh[i], errors);
      out[2 * i] = errors.carriedLow();
    }
    checkNoFailure();
    return out;
  }

  private long[] moduloWide() {
    for (int i = 0; i < ROWS; i++) {
      out[2 * i + 1] =
          Int128Definitions.moduloInt128Wide(
              leftLow[i], leftHigh[i], rightLow[i], rightHigh[i], errors);
      out[2 * i] = errors.carriedLow();
    }
    checkNoFailure();
    return out;
  }

  private long[] dividePair() {
    for (int i = 0; i < ROWS; i++) {
      long ll = leftLow[i];
      long lh = leftHigh[i];
      long rl = rightLow[i];
      long rh = rightHigh[i];
      boolean zero = (rl | rh) == 0;
      boolean overflow = lh == Long.MIN_VALUE && ll == 0 && (rl & rh) == -1L;
      if (zero || overflow) {
        errors.fail();
      }
      out[2 * i] = zero ? 0L : Int128Math.divideLow(ll, lh, rl, rh);
      out[2 * i + 1] = zero ? 0L : Int128Math.divideHigh(ll, lh, rl, rh);
    }
    checkNoFailure();
    return out;
  }

  private long[] moduloPair() {
    for (int i = 0; i < ROWS; i++) {
      long ll = leftLow[i];
      long lh = leftHigh[i];
      long rl = rightLow[i];
      long rh = rightHigh[i];
      boolean zero = (rl | rh) == 0;
      if (zero) {
        errors.fail();
      }
      out[2 * i] = zero ? 0L : Int128Math.remainderLow(ll, lh, rl, rh);
      out[2 * i + 1] = zero ? 0L : Int128Math.remainderHigh(ll, lh, rl, rh);
    }
    checkNoFailure();
    return out;
  }

  private void checkNoFailure() {
    if (errors.takeFailure()) {
      throw new IllegalStateException("unexpected division failure");
    }
  }
}
