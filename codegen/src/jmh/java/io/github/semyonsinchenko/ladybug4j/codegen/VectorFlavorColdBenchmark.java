package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.VectorFlavors;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;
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
 * Cold cost of the compare-to-bitmask flavor: one 2048-row {@code INT64} batch compared with a
 * constant into 32 result words, by a plain scalar word loop ({@code scalar}), by the shipped
 * shared method that takes the operator as an {@code int} ({@code shared}, {@link
 * VectorFlavors#compareInt64Word}), and by one Vector API method per operator ({@code
 * perOperator}). {@code operators} is how many of the six operators the calls cycle through, so the
 * shared method sees one operator or all six. Run in single-shot mode with no warm-up and many
 * forks to see the time and allocation of the first calls in a fresh process, and in average-time
 * mode for the steady state; a bound for the decision on running vector kernels only once warm, not
 * a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class VectorFlavorColdBenchmark {

  private static final int ROWS = 2048;
  private static final int WORDS = ROWS / 64;
  private static final VectorSpecies<Long> LONGS = LongVector.SPECIES_PREFERRED;

  @Param({"1", "6"})
  public int operators;

  private Arena arena;
  private MemorySegment values;
  private long constant;
  private int call;

  @Setup(Level.Trial)
  public void open() {
    arena = Arena.ofConfined();
    values = arena.allocate(ROWS * 8L, 64);
    Random random = new Random(1511);
    for (int i = 0; i < ROWS; i++) {
      values.set(NativeLayouts.LE_LONG, (long) i << 3, random.nextInt(1000));
    }
    constant = 500;
  }

  @TearDown(Level.Trial)
  public void close() {
    arena.close();
  }

  private int nextOperator() {
    return call++ % operators;
  }

  @Benchmark
  public long scalar() {
    final MemorySegment data = values;
    final long c = constant;
    final int op = nextOperator();
    long bits = 0;
    for (int w = 0; w < WORDS; w++) {
      long word = 0;
      long base = (long) w << 6;
      for (int i = 0; i < 64; i++) {
        long v = data.get(NativeLayouts.LE_LONG, (base + i) << 3);
        boolean hit =
            switch (op) {
              case VectorFlavors.EQ -> v == c;
              case VectorFlavors.NE -> v != c;
              case VectorFlavors.LT -> v < c;
              case VectorFlavors.LE -> v <= c;
              case VectorFlavors.GT -> v > c;
              default -> v >= c;
            };
        word |= (hit ? 1L : 0L) << i;
      }
      bits += Long.bitCount(word);
    }
    return bits;
  }

  @Benchmark
  public long shared() {
    final MemorySegment data = values;
    final long c = constant;
    final int op = nextOperator();
    long bits = 0;
    for (int w = 0; w < WORDS; w++) {
      bits += Long.bitCount(VectorFlavors.compareInt64Word(data, (long) w << 6, c, op));
    }
    return bits;
  }

  @Benchmark
  public long perOperator() {
    final MemorySegment data = values;
    final long c = constant;
    long bits = 0;
    switch (nextOperator()) {
      case VectorFlavors.EQ -> {
        for (int w = 0; w < WORDS; w++) {
          bits += Long.bitCount(eq(data, (long) w << 6, c));
        }
      }
      case VectorFlavors.NE -> {
        for (int w = 0; w < WORDS; w++) {
          bits += Long.bitCount(ne(data, (long) w << 6, c));
        }
      }
      case VectorFlavors.LT -> {
        for (int w = 0; w < WORDS; w++) {
          bits += Long.bitCount(lt(data, (long) w << 6, c));
        }
      }
      case VectorFlavors.LE -> {
        for (int w = 0; w < WORDS; w++) {
          bits += Long.bitCount(le(data, (long) w << 6, c));
        }
      }
      case VectorFlavors.GT -> {
        for (int w = 0; w < WORDS; w++) {
          bits += Long.bitCount(gt(data, (long) w << 6, c));
        }
      }
      default -> {
        for (int w = 0; w < WORDS; w++) {
          bits += Long.bitCount(ge(data, (long) w << 6, c));
        }
      }
    }
    return bits;
  }

  private static long eq(MemorySegment data, long firstRow, long c) {
    long word = 0;
    for (int lane = 0; lane < 64; lane += LONGS.length()) {
      word |= load(data, firstRow + lane).compare(VectorOperators.EQ, c).toLong() << lane;
    }
    return word;
  }

  private static long ne(MemorySegment data, long firstRow, long c) {
    long word = 0;
    for (int lane = 0; lane < 64; lane += LONGS.length()) {
      word |= load(data, firstRow + lane).compare(VectorOperators.NE, c).toLong() << lane;
    }
    return word;
  }

  private static long lt(MemorySegment data, long firstRow, long c) {
    long word = 0;
    for (int lane = 0; lane < 64; lane += LONGS.length()) {
      word |= load(data, firstRow + lane).compare(VectorOperators.LT, c).toLong() << lane;
    }
    return word;
  }

  private static long le(MemorySegment data, long firstRow, long c) {
    long word = 0;
    for (int lane = 0; lane < 64; lane += LONGS.length()) {
      word |= load(data, firstRow + lane).compare(VectorOperators.LE, c).toLong() << lane;
    }
    return word;
  }

  private static long gt(MemorySegment data, long firstRow, long c) {
    long word = 0;
    for (int lane = 0; lane < 64; lane += LONGS.length()) {
      word |= load(data, firstRow + lane).compare(VectorOperators.GT, c).toLong() << lane;
    }
    return word;
  }

  private static long ge(MemorySegment data, long firstRow, long c) {
    long word = 0;
    for (int lane = 0; lane < 64; lane += LONGS.length()) {
      word |= load(data, firstRow + lane).compare(VectorOperators.GE, c).toLong() << lane;
    }
    return word;
  }

  private static LongVector load(MemorySegment data, long row) {
    return LongVector.fromMemorySegment(LONGS, data, row << 3, java.nio.ByteOrder.LITTLE_ENDIAN);
  }
}
