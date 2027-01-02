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
 * The constant-divisor flavor of the {@code INT128} division and remainder definitions (change
 * 083): 2048 two-word dividends divided by a divisor the JIT sees as a variable, as a fused stage
 * reads it from a constant slot. {@code plain*} calls the carrying definitions per row; {@code
 * byMagic*} calls their {@code ByMagic} overloads with the reciprocal computed once per trial, and
 * {@code byMagic*Pair} computes the reciprocal result once per word, as the definitions did before
 * they carried the low word. {@code dividendBits} is the dividends' width: 64 keeps the high word a
 * sign extension (the plain path's cheaper one-word case), 100 matches scenario {@code a.big}
 * (uniform in {@code ±10^30}).
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class Int128ConstantDivisorBenchmark {

  private static final int ROWS = 2048;
  private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED;

  @Param({"1000003", "1000000007", "-97"})
  public long divisor;

  @Param({"64", "100"})
  public int dividendBits;

  private Arena arena;
  private MemorySegment dividends;
  private MemorySegment out;
  private ErrorSink errors;
  private long divisorHigh;
  private long magic;
  private int shift;

  @Setup(Level.Trial)
  public void open() {
    arena = Arena.ofConfined();
    dividends = arena.allocate(ROWS * 16L, 64);
    out = arena.allocate(ROWS * 16L, 64);
    SplittableRandom random = new SplittableRandom(830);
    for (int i = 0; i < ROWS; i++) {
      long low = random.nextLong();
      long high = dividendBits <= 64 ? low >> 63 : random.nextLong() >> (128 - dividendBits);
      dividends.setAtIndex(LONG, 2L * i, low);
      dividends.setAtIndex(LONG, 2L * i + 1, high);
    }
    errors = new ErrorSink();
    divisorHigh = divisor >> 63;
    magic = DivisorMagic.int128Reciprocal(divisor, divisorHigh);
    shift = DivisorMagic.int128Shift(divisor, divisorHigh);
  }

  @TearDown(Level.Trial)
  public void close() {
    arena.close();
  }

  @Benchmark
  public MemorySegment plainModulo() {
    final long dl = divisor;
    final long dh = divisorHigh;
    for (int i = 0; i < ROWS; i++) {
      long l = dividends.getAtIndex(LONG, 2L * i);
      long h = dividends.getAtIndex(LONG, 2L * i + 1);
      out.setAtIndex(LONG, 2L * i + 1, Int128Definitions.moduloInt128Wide(l, h, dl, dh, errors));
      out.setAtIndex(LONG, 2L * i, errors.carriedLow());
    }
    return out;
  }

  @Benchmark
  public MemorySegment byMagicModulo() {
    final long dl = divisor;
    final long dh = divisorHigh;
    final long m = magic;
    final int s = shift;
    for (int i = 0; i < ROWS; i++) {
      long l = dividends.getAtIndex(LONG, 2L * i);
      long h = dividends.getAtIndex(LONG, 2L * i + 1);
      out.setAtIndex(
          LONG, 2L * i + 1, Int128Definitions.moduloInt128ByMagicWide(l, h, dl, dh, m, s, errors));
      out.setAtIndex(LONG, 2L * i, errors.carriedLow());
    }
    return out;
  }

  /** The reciprocal remainder as a word pair, each word computing the remainder. */
  @Benchmark
  public MemorySegment byMagicModuloPair() {
    final long dl = divisor;
    final long m = magic;
    final int s = shift;
    for (int i = 0; i < ROWS; i++) {
      long l = dividends.getAtIndex(LONG, 2L * i);
      long h = dividends.getAtIndex(LONG, 2L * i + 1);
      out.setAtIndex(LONG, 2L * i, DivisorMagic.int128RemainderLow(l, h, dl, m, s));
      out.setAtIndex(LONG, 2L * i + 1, DivisorMagic.int128RemainderLow(l, h, dl, m, s) >> 63);
    }
    return out;
  }

  @Benchmark
  public MemorySegment plainDivide() {
    final long dl = divisor;
    final long dh = divisorHigh;
    for (int i = 0; i < ROWS; i++) {
      long l = dividends.getAtIndex(LONG, 2L * i);
      long h = dividends.getAtIndex(LONG, 2L * i + 1);
      out.setAtIndex(LONG, 2L * i + 1, Int128Definitions.divideInt128Wide(l, h, dl, dh, errors));
      out.setAtIndex(LONG, 2L * i, errors.carriedLow());
    }
    return out;
  }

  @Benchmark
  public MemorySegment byMagicDivide() {
    final long dl = divisor;
    final long dh = divisorHigh;
    final long m = magic;
    final int s = shift;
    for (int i = 0; i < ROWS; i++) {
      long l = dividends.getAtIndex(LONG, 2L * i);
      long h = dividends.getAtIndex(LONG, 2L * i + 1);
      out.setAtIndex(
          LONG, 2L * i + 1, Int128Definitions.divideInt128ByMagicWide(l, h, dl, dh, m, s, errors));
      out.setAtIndex(LONG, 2L * i, errors.carriedLow());
    }
    return out;
  }

  /** The reciprocal quotient as a word pair, each word computing the quotient. */
  @Benchmark
  public MemorySegment byMagicDividePair() {
    final long dl = divisor;
    final long m = magic;
    final int s = shift;
    for (int i = 0; i < ROWS; i++) {
      long l = dividends.getAtIndex(LONG, 2L * i);
      long h = dividends.getAtIndex(LONG, 2L * i + 1);
      out.setAtIndex(LONG, 2L * i, DivisorMagic.int128QuotientLow(l, h, dl, m, s));
      out.setAtIndex(LONG, 2L * i + 1, DivisorMagic.int128QuotientHigh(l, h, dl, m, s));
    }
    return out;
  }
}
