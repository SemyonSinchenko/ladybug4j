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
 * The constant-divisor flavor of the signed division and remainder definitions: 2048 rows of a
 * column divided by a divisor the JIT sees as a variable, as a fused stage reads it from a constant
 * slot. {@code plain*} calls the plain definition per row; {@code byMagic*} calls its {@code
 * ByMagic} overload with the reciprocal computed once per trial, as the stage's constants hold it.
 * Dividends cover the whole signed range of the width.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class ConstantDivisorBenchmark {

  private static final int ROWS = 2048;
  private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED;
  private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT_UNALIGNED;

  @Param({"7", "100", "1000003", "-97"})
  public long divisor;

  private Arena arena;
  private MemorySegment longs;
  private MemorySegment ints;
  private MemorySegment out;
  private ErrorSink errors;
  private long magic;
  private int shift;

  @Setup(Level.Trial)
  public void open() {
    arena = Arena.ofConfined();
    longs = arena.allocate(ROWS * 8L, 64);
    ints = arena.allocate(ROWS * 4L, 64);
    out = arena.allocate(ROWS * 8L, 64);
    SplittableRandom random = new SplittableRandom(570);
    for (int i = 0; i < ROWS; i++) {
      longs.setAtIndex(LONG, i, random.nextLong() >> random.nextInt(40));
      ints.setAtIndex(INT, i, random.nextInt());
    }
    errors = new ErrorSink();
    magic = DivisorMagic.magic(divisor);
    shift = DivisorMagic.shift(divisor);
  }

  @TearDown(Level.Trial)
  public void close() {
    arena.close();
  }

  @Benchmark
  public MemorySegment plainModulo() {
    final long d = divisor;
    for (int i = 0; i < ROWS; i++) {
      out.setAtIndex(LONG, i, ArithmeticDefinitions.modulo(longs.getAtIndex(LONG, i), d, errors));
    }
    return out;
  }

  @Benchmark
  public MemorySegment byMagicModulo() {
    final long d = divisor;
    final long m = magic;
    final int s = shift;
    for (int i = 0; i < ROWS; i++) {
      out.setAtIndex(
          LONG, i, ArithmeticDefinitions.moduloByMagic(longs.getAtIndex(LONG, i), d, m, s, errors));
    }
    return out;
  }

  @Benchmark
  public MemorySegment plainDivide() {
    final long d = divisor;
    for (int i = 0; i < ROWS; i++) {
      out.setAtIndex(LONG, i, ArithmeticDefinitions.divide(longs.getAtIndex(LONG, i), d, errors));
    }
    return out;
  }

  @Benchmark
  public MemorySegment byMagicDivide() {
    final long d = divisor;
    final long m = magic;
    final int s = shift;
    for (int i = 0; i < ROWS; i++) {
      out.setAtIndex(
          LONG, i, ArithmeticDefinitions.divideByMagic(longs.getAtIndex(LONG, i), d, m, s, errors));
    }
    return out;
  }

  @Benchmark
  public MemorySegment plainModuloInt32() {
    final int d = (int) divisor;
    for (int i = 0; i < ROWS; i++) {
      out.setAtIndex(INT, i, ArithmeticDefinitions.moduloInt32(ints.getAtIndex(INT, i), d, errors));
    }
    return out;
  }

  @Benchmark
  public MemorySegment byMagicModuloInt32() {
    final int d = (int) divisor;
    final long m = magic;
    final int s = shift;
    for (int i = 0; i < ROWS; i++) {
      out.setAtIndex(
          INT,
          i,
          ArithmeticDefinitions.moduloInt32ByMagic(ints.getAtIndex(INT, i), d, m, s, errors));
    }
    return out;
  }
}
