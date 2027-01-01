package io.github.semyonsinchenko.ladybug4j.function.kernel;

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
 * Three ways to express {@code FLOOR} of a 64-bit decimal over 2048 rows, all computing the same
 * unscaled quotient. {@code factorFloor} is the shipped definition with {@code 10^scale} as an
 * operand the JIT sees as a variable, as a fused stage's constant slot or an interpreter batch
 * provides it; {@code literalFloor} divides by a compile-time literal, which C2 itself turns into a
 * multiply-shift and which a generated stage could only get by emitting the factor as a literal;
 * {@code magicFloor} divides through {@link DivisorMagic} with the reciprocal computed once, as the
 * {@code ByMagic} integer divisions do. {@code factorFloor128} is the 128-bit definition over the
 * same values widened, for the cost of the wide path. Dividends are spread over the signed range of
 * {@code DECIMAL(18, scale)}. A smoke measurement, not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class DecimalFloorBenchmark {

  private static final int ROWS = 2048;
  private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED;

  @Param({"2", "4", "10"})
  public int scale;

  private Arena arena;
  private MemorySegment values;
  private MemorySegment out;
  private long factor;
  private long magic;
  private int shift;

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
    factor = 1;
    for (int i = 0; i < scale; i++) {
      factor *= 10;
    }
    magic = DivisorMagic.magic(factor);
    shift = DivisorMagic.shift(factor);
  }

  @TearDown(Level.Trial)
  public void close() {
    arena.close();
  }

  @Benchmark
  public MemorySegment factorFloor() {
    final long f = factor;
    for (int i = 0; i < ROWS; i++) {
      out.setAtIndex(LONG, i, DecimalDefinitions.floorDecimal64(values.getAtIndex(LONG, i), f));
    }
    return out;
  }

  @Benchmark
  public MemorySegment literalFloor() {
    switch (scale) {
      case 2 -> literalFloor100();
      case 4 -> literalFloor10000();
      default -> literalFloor10000000000();
    }
    return out;
  }

  @Benchmark
  public MemorySegment magicFloor() {
    final long f = factor;
    final long m = magic;
    final int s = shift;
    for (int i = 0; i < ROWS; i++) {
      long value = values.getAtIndex(LONG, i);
      long quotient = DivisorMagic.quotient(value, m, s);
      out.setAtIndex(LONG, i, value < 0 && quotient * f != value ? quotient - 1 : quotient);
    }
    return out;
  }

  @Benchmark
  public MemorySegment factorFloor128() {
    final long f = factor;
    for (int i = 0; i < ROWS; i++) {
      long value = values.getAtIndex(LONG, i);
      long high = value >> 63;
      out.setAtIndex(LONG, 2 * i, DecimalDefinitions.floorDecimal128Low(value, high, f, 0));
      out.setAtIndex(LONG, 2 * i + 1, DecimalDefinitions.floorDecimal128High(value, high, f, 0));
    }
    return out;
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
