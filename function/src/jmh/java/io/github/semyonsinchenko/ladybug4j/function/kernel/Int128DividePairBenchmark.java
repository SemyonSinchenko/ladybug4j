package io.github.semyonsinchenko.ladybug4j.function.kernel;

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
 * {@code INT128} {@code /} over 1024 rows of signed operands, as a Low and High definition pair
 * ({@code pair}, the shipped form, each word running its own division) against the Low definition
 * alone ({@code lowOnly}, about one division per row, the floor a carrying definition could reach),
 * for divisors below 2^64 ({@code narrow}) and above ({@code wide}). It decides whether the pair
 * repeats work C2 does not share. A smoke measurement, not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class Int128DividePairBenchmark {

  private static final int ROWS = 1024;

  @Param({"narrow", "wide"})
  public String divisor;

  private final long[] leftLow = new long[ROWS];
  private final long[] leftHigh = new long[ROWS];
  private final long[] rightLow = new long[ROWS];
  private final long[] rightHigh = new long[ROWS];
  private final long[] out = new long[2 * ROWS];
  private final ErrorSink errors = new ErrorSink();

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
  }

  @Benchmark
  public long[] pair() {
    for (int i = 0; i < ROWS; i++) {
      out[2 * i] =
          Int128Definitions.divideInt128Low(leftLow[i], leftHigh[i], rightLow[i], rightHigh[i]);
      out[2 * i + 1] =
          Int128Definitions.divideInt128High(
              leftLow[i], leftHigh[i], rightLow[i], rightHigh[i], errors);
    }
    if (errors.takeFailure()) {
      throw new IllegalStateException("unexpected division failure");
    }
    return out;
  }

  @Benchmark
  public long[] lowOnly() {
    for (int i = 0; i < ROWS; i++) {
      out[2 * i] =
          Int128Definitions.divideInt128Low(leftLow[i], leftHigh[i], rightLow[i], rightHigh[i]);
    }
    return out;
  }
}
