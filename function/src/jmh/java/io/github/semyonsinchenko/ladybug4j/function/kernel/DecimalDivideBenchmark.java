package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.DecimalDivision;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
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
 * Decimal {@code /} over 1024 rows of operands widened to {@code DECIMAL(38, s)}, in three shapes:
 * {@code word}, {@code DECIMAL(4, 1) / DECIMAL(4, 1)} into a 64-bit {@code DECIMAL(10, 6)}; {@code
 * narrow128}, {@code DECIMAL(18, 2) / DECIMAL(18, 2)} into {@code DECIMAL(38, 20)}, whose divisors
 * fit one word; {@code wide128}, {@code DECIMAL(38, 10)} operands with divisors above {@code 2^64}
 * into {@code DECIMAL(38, 6)}. {@code definitions} calls the shipped definitions as the interpreter
 * does (a 128-bit result through its carrying {@code Wide} definition, computed once per row);
 * {@code pair} repeats the work of the replaced Low and High definitions, which computed the
 * quotient per word; {@code oneMagnitude} computes the unsigned magnitude once per row, the floor;
 * {@code bigDecimal} divides precomputed {@link BigDecimal} operands with {@code HALF_UP} and
 * unpacks the unscaled result, the obvious alternative. A smoke measurement, not a benchmark
 * conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class DecimalDivideBenchmark {

  private static final int ROWS = 1024;

  @Param({"word", "narrow128", "wide128"})
  public String shape;

  private final long[] leftLow = new long[ROWS];
  private final long[] leftHigh = new long[ROWS];
  private final long[] rightLow = new long[ROWS];
  private final long[] rightHigh = new long[ROWS];
  private final BigDecimal[] left = new BigDecimal[ROWS];
  private final BigDecimal[] right = new BigDecimal[ROWS];
  private final long[] out = new long[2 * ROWS];
  private final ErrorSink errors = new ErrorSink();
  private long exponent;
  private int resultScale;
  private boolean wordResult;
  private long boundLow;
  private long boundHigh;

  @Setup(Level.Trial)
  public void open() {
    SplittableRandom random = new SplittableRandom(365);
    int leftScale;
    int rightScale;
    for (int i = 0; i < ROWS; i++) {
      BigInteger l;
      BigInteger r;
      switch (shape) {
        case "word" -> {
          l = BigInteger.valueOf(random.nextLong(-9_999, 10_000));
          r = BigInteger.valueOf(random.nextLong(10, 10_000) * (random.nextBoolean() ? 1 : -1));
        }
        case "narrow128" -> {
          l =
              BigInteger.valueOf(
                  random.nextLong(-999_999_999_999_999_999L, 1_000_000_000_000_000_000L));
          r =
              BigInteger.valueOf(
                  random.nextLong(100, 1_000_000_000_000_000_000L)
                      * (random.nextBoolean() ? 1 : -1));
        }
        case "wide128" -> {
          l = randomBits(random, 122);
          r = BigInteger.ONE.shiftLeft(64).add(randomBits(random, 100).abs());
          r = random.nextBoolean() ? r : r.negate();
        }
        default -> throw new IllegalArgumentException(shape);
      }
      leftLow[i] = l.longValue();
      leftHigh[i] = l.shiftRight(64).longValue();
      rightLow[i] = r.longValue();
      rightHigh[i] = r.shiftRight(64).longValue();
      leftScale = shape.equals("word") ? 1 : shape.equals("narrow128") ? 2 : 10;
      rightScale = leftScale;
      left[i] = new BigDecimal(l, leftScale);
      right[i] = new BigDecimal(r, rightScale);
    }
    int precision;
    switch (shape) {
      case "word" -> {
        resultScale = 6;
        precision = 10;
      }
      case "narrow128" -> {
        resultScale = 20;
        precision = 38;
      }
      default -> {
        resultScale = 6;
        precision = 38;
      }
    }
    // Both operands share a scale, so the dividend is scaled by the result's scale.
    exponent = resultScale;
    wordResult = precision <= 18;
    BigInteger bound = BigInteger.TEN.pow(precision);
    boundLow = bound.longValue();
    boundHigh = bound.shiftRight(64).longValue();
  }

  private static BigInteger randomBits(SplittableRandom random, int bits) {
    BigInteger value = BigInteger.valueOf(random.nextLong()).shiftLeft(64);
    value =
        value.or(
            BigInteger.valueOf(random.nextLong())
                .and(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)));
    return value.shiftRight(128 - bits);
  }

  @Benchmark
  public long[] definitions() {
    if (wordResult) {
      for (int i = 0; i < ROWS; i++) {
        out[i] =
            DecimalDefinitions.divideDecimal128To64(
                leftLow[i], leftHigh[i], rightLow[i], rightHigh[i], exponent, boundLow, errors);
      }
    } else {
      for (int i = 0; i < ROWS; i++) {
        out[2 * i + 1] =
            DecimalDefinitions.divideDecimal128To128Wide(
                leftLow[i],
                leftHigh[i],
                rightLow[i],
                rightHigh[i],
                exponent,
                boundLow,
                boundHigh,
                errors);
        out[2 * i] = errors.carriedLow();
      }
    }
    if (errors.takeFailure()) {
      throw new IllegalStateException("unexpected division failure");
    }
    return out;
  }

  /**
   * The replaced two-word form: a Low and a High definition, each running the division, and the
   * High one a third time for a negative quotient's carry.
   */
  @Benchmark
  public long[] pair() {
    for (int i = 0; i < ROWS; i++) {
      long l = leftLow[i];
      long lh = leftHigh[i];
      long r = rightLow[i];
      long rh = rightHigh[i];
      DecimalDivision.magnitudeHigh(l, lh, r, rh, exponent, boundLow, boundHigh, errors);
      long lowMagnitude = errors.carriedLow();
      boolean negate = DecimalDivision.negative(lh, rh);
      out[2 * i] = negate ? Int128Math.negateLow(lowMagnitude) : lowMagnitude;
      long highMagnitude =
          DecimalDivision.magnitudeHigh(l, lh, r, rh, exponent, boundLow, boundHigh, errors);
      if (negate) {
        DecimalDivision.magnitudeHigh(l, lh, r, rh, exponent, boundLow, boundHigh, errors);
        highMagnitude = Int128Math.negateHigh(errors.carriedLow(), highMagnitude);
      }
      out[2 * i + 1] = highMagnitude;
    }
    return out;
  }

  @Benchmark
  public long[] oneMagnitude() {
    for (int i = 0; i < ROWS; i++) {
      out[i] =
          DecimalDivision.magnitudeHigh(
              leftLow[i],
              leftHigh[i],
              rightLow[i],
              rightHigh[i],
              exponent,
              boundLow,
              boundHigh,
              errors);
    }
    return out;
  }

  @Benchmark
  public long[] bigDecimal() {
    final int scale = resultScale;
    for (int i = 0; i < ROWS; i++) {
      BigInteger unscaled = left[i].divide(right[i], scale, RoundingMode.HALF_UP).unscaledValue();
      out[2 * i] = unscaled.longValue();
      out[2 * i + 1] = unscaled.shiftRight(64).longValue();
    }
    return out;
  }
}
