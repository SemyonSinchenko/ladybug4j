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
 * The downscaling cast from {@code DECIMAL(38, 30)} to {@code DECIMAL(38, 30 - shift)} over 1,024
 * values spread over the source's range: the carrying definition ({@code wide}, one division per
 * row) against the work of the {@code Low} and {@code High} pair it replaced ({@code pair}, the low
 * word's division once for the low word and again, with the high word's, for the high word). A
 * {@code shift} of 4 or 18 has a factor below 2^63 and divides by its reciprocal; 20 divides. A
 * smoke measurement, not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class DecimalDownscaleBenchmark {

  private static final int ROWS = 1024;

  @Param({"4", "18", "20"})
  public int shift;

  private final long[] valueLow = new long[ROWS];
  private final long[] valueHigh = new long[ROWS];
  private final long[] out = new long[2 * ROWS];
  private final ErrorSink errors = new ErrorSink();
  private long factorLow;
  private long factorHigh;
  private long boundLow;
  private long boundHigh;
  private long reciprocal;
  private long reciprocalShift;

  @Setup(Level.Trial)
  public void open() {
    SplittableRandom random = new SplittableRandom(521);
    for (int i = 0; i < ROWS; i++) {
      // |value| < 2^125 < 10^38.
      valueLow[i] = random.nextLong();
      valueHigh[i] = random.nextLong() >> 3;
    }
    factorLow = Int128Math.pow10Low(shift);
    factorHigh = Int128Math.pow10High(shift);
    boundLow = Int128Math.pow10Low(38);
    boundHigh = Int128Math.pow10High(38);
    reciprocal = DivisorMagic.int128Reciprocal(factorLow, factorHigh);
    reciprocalShift = DivisorMagic.int128Shift(factorLow, factorHigh);
  }

  @Benchmark
  public long[] wide() {
    for (int i = 0; i < ROWS; i++) {
      out[2 * i + 1] =
          DecimalDefinitions.downscaleDecimal128ToDecimal128Wide(
              valueLow[i],
              valueHigh[i],
              factorLow,
              factorHigh,
              boundLow,
              boundHigh,
              30,
              reciprocal,
              reciprocalShift,
              errors);
      out[2 * i] = errors.carriedLow();
    }
    checkNoFailure();
    return out;
  }

  @Benchmark
  public long[] pair() {
    for (int i = 0; i < ROWS; i++) {
      long ll = valueLow[i];
      long lh = valueHigh[i];
      long halfLow = (factorLow >>> 1) | (factorHigh << 63);
      long halfHigh = factorHigh >> 1;
      long roundedLow =
          lh < 0 ? Int128Math.subtractLow(ll, halfLow) : Int128Math.addLow(ll, halfLow);
      long roundedHigh =
          lh < 0
              ? Int128Math.subtractHigh(ll, lh, halfLow, halfHigh)
              : Int128Math.addHigh(ll, lh, halfLow, halfHigh);
      out[2 * i] = lowWord(roundedLow, roundedHigh);
      long low = lowWord(roundedLow, roundedHigh);
      long high =
          DivisorMagic.divideByFactorHigh(
              roundedLow, roundedHigh, factorLow, factorHigh, reciprocal, reciprocalShift);
      if (!Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
        errors.fail();
      }
      out[2 * i + 1] = high;
    }
    checkNoFailure();
    return out;
  }

  private long lowWord(long roundedLow, long roundedHigh) {
    return DivisorMagic.divideByFactorLow(
        roundedLow, roundedHigh, factorLow, factorHigh, reciprocal, reciprocalShift);
  }

  private void checkNoFailure() {
    if (errors.takeFailure()) {
      throw new IllegalStateException("unexpected downscale failure");
    }
  }
}
