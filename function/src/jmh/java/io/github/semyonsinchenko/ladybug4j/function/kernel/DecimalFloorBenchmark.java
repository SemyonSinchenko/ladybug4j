package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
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
import org.openjdk.jmh.annotations.TearDown;

/**
 * {@code FLOOR} of a decimal over 2048 rows, all forms computing the same unscaled quotient. {@code
 * definitionFloor} is the shipped definition with the factor and its {@link DivisorMagic}
 * reciprocal as loop invariants, as the interpreter passes its kernel constants; {@code
 * literalDefinitionFloor} is the same definition with the constants as literals, as a fused stage
 * inlines them. The references are the division forms the definition replaced: {@code
 * divisionFloor} divides by a loop-invariant factor (the interpreter before), {@code
 * literalDivisionFloor} by a literal, which C2 strength-reduces itself (a fused stage before). The
 * {@code 128} forms run the 128-bit definition through the factor's {@code int128Reciprocal} and
 * the {@link Int128Math} division it replaced, over the same values widened and, for {@code Wide},
 * over dividends whose high word is in use. Dividends are spread over the signed range of {@code
 * DECIMAL(18, scale)}.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class DecimalFloorBenchmark {

  private static final int ROWS = 2048;
  private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED;

  private static final long MAGIC_2 = DivisorMagic.magic(100L);
  private static final long SHIFT_2 = DivisorMagic.shift(100L);
  private static final long MAGIC_4 = DivisorMagic.magic(10_000L);
  private static final long SHIFT_4 = DivisorMagic.shift(10_000L);
  private static final long MAGIC_10 = DivisorMagic.magic(10_000_000_000L);
  private static final long SHIFT_10 = DivisorMagic.shift(10_000_000_000L);

  @Param({"2", "4", "10"})
  public int scale;

  private Arena arena;
  private MemorySegment values;
  private MemorySegment out;
  private long factor;
  private long magic;
  private long shift;
  private long reciprocal;
  private long reciprocalShift;

  @Setup(Level.Trial)
  public void open() {
    arena = Arena.ofConfined();
    values = arena.allocate(ROWS * 8L, 64);
    out = arena.allocate(ROWS * 16L, 64);
    SplittableRandom random = new SplittableRandom(364);
    for (int i = 0; i < ROWS; i++) {
      values.setAtIndex(
          LONG, i, random.nextLong(-999_999_999_999_999_999L, 1_000_000_000_000_000_000L));
    }
    factor = Int128Math.pow10Low(scale);
    magic = DivisorMagic.magic(factor);
    shift = DivisorMagic.shift(factor);
    reciprocal = DivisorMagic.int128Reciprocal(factor, 0);
    reciprocalShift = DivisorMagic.int128Shift(factor, 0);
  }

  @TearDown(Level.Trial)
  public void close() {
    arena.close();
  }

  @Benchmark
  public MemorySegment definitionFloor() {
    final long f = factor;
    final long m = magic;
    final long s = shift;
    for (int i = 0; i < ROWS; i++) {
      out.setAtIndex(
          LONG, i, DecimalDefinitions.floorDecimal64(values.getAtIndex(LONG, i), f, m, s));
    }
    return out;
  }

  @Benchmark
  public MemorySegment literalDefinitionFloor() {
    switch (scale) {
      case 2 -> {
        for (int i = 0; i < ROWS; i++) {
          out.setAtIndex(
              LONG,
              i,
              DecimalDefinitions.floorDecimal64(
                  values.getAtIndex(LONG, i), 100L, MAGIC_2, SHIFT_2));
        }
      }
      case 4 -> {
        for (int i = 0; i < ROWS; i++) {
          out.setAtIndex(
              LONG,
              i,
              DecimalDefinitions.floorDecimal64(
                  values.getAtIndex(LONG, i), 10_000L, MAGIC_4, SHIFT_4));
        }
      }
      default -> {
        for (int i = 0; i < ROWS; i++) {
          out.setAtIndex(
              LONG,
              i,
              DecimalDefinitions.floorDecimal64(
                  values.getAtIndex(LONG, i), 10_000_000_000L, MAGIC_10, SHIFT_10));
        }
      }
    }
    return out;
  }

  @Benchmark
  public MemorySegment divisionFloor() {
    final long f = factor;
    for (int i = 0; i < ROWS; i++) {
      long value = values.getAtIndex(LONG, i);
      long quotient = value / f;
      out.setAtIndex(LONG, i, value < 0 && quotient * f != value ? quotient - 1 : quotient);
    }
    return out;
  }

  @Benchmark
  public MemorySegment literalDivisionFloor() {
    switch (scale) {
      case 2 -> literalFloor100();
      case 4 -> literalFloor10000();
      default -> literalFloor10000000000();
    }
    return out;
  }

  @Benchmark
  public MemorySegment definitionFloor128() {
    floor128(63);
    return out;
  }

  @Benchmark
  public MemorySegment definitionFloor128Wide() {
    floor128(40);
    return out;
  }

  @Benchmark
  public MemorySegment divisionFloor128() {
    divisionFloor128(63);
    return out;
  }

  @Benchmark
  public MemorySegment divisionFloor128Wide() {
    divisionFloor128(40);
    return out;
  }

  /** The 128-bit definition over dividends whose high word is {@code value >> highShift}. */
  private void floor128(int highShift) {
    final long f = factor;
    final long r = reciprocal;
    final long s = reciprocalShift;
    for (int i = 0; i < ROWS; i++) {
      long value = values.getAtIndex(LONG, i);
      long high = value >> highShift;
      out.setAtIndex(LONG, 2 * i, DecimalDefinitions.floorDecimal128Low(value, high, f, 0, r, s));
      out.setAtIndex(
          LONG, 2 * i + 1, DecimalDefinitions.floorDecimal128High(value, high, f, 0, r, s));
    }
  }

  /** The {@link Int128Math} division the 128-bit definition replaced. */
  private void divisionFloor128(int highShift) {
    final long f = factor;
    for (int i = 0; i < ROWS; i++) {
      long value = values.getAtIndex(LONG, i);
      long high = value >> highShift;
      long quotientLow = Int128Math.divideLow(value, high, f, 0);
      long quotientHigh = Int128Math.divideHigh(value, high, f, 0);
      boolean down = high < 0 && Int128Math.hasRemainder(value, high, f, 0);
      out.setAtIndex(LONG, 2 * i, down ? Int128Math.subtractLow(quotientLow, 1) : quotientLow);
      out.setAtIndex(
          LONG,
          2 * i + 1,
          down ? Int128Math.subtractHigh(quotientLow, quotientHigh, 1, 0) : quotientHigh);
    }
  }

  private void literalFloor100() {
    for (int i = 0; i < ROWS; i++) {
      long value = values.getAtIndex(LONG, i);
      long quotient = value / 100L;
      out.setAtIndex(LONG, i, value < 0 && quotient * 100L != value ? quotient - 1 : quotient);
    }
  }

  private void literalFloor10000() {
    for (int i = 0; i < ROWS; i++) {
      long value = values.getAtIndex(LONG, i);
      long quotient = value / 10_000L;
      out.setAtIndex(LONG, i, value < 0 && quotient * 10_000L != value ? quotient - 1 : quotient);
    }
  }

  private void literalFloor10000000000() {
    for (int i = 0; i < ROWS; i++) {
      long value = values.getAtIndex(LONG, i);
      long quotient = value / 10_000_000_000L;
      out.setAtIndex(
          LONG, i, value < 0 && quotient * 10_000_000_000L != value ? quotient - 1 : quotient);
    }
  }
}
