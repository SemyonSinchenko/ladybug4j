package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteOrder;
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
 * Change 124.9 design D10, the phase-gated Vector API kernel: {@code INT64 < constant} over 2048
 * rows into a bitmask, ANDed with the selection and validity words. {@code scalarWordLoop} is the
 * D2 dense-loop shape the generated interpreter kernels run; {@code vectorCompare} compares a
 * species-width lane group at a time and ORs {@code VectorMask.toLong()} into the word. The kernel
 * stays a benchmark prototype until its decision record in {@code
 * docs/not-for-humans/kernel-decisions.md} shows the required win on the gate machine.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class CompareToBitmaskBenchmark {

  private static final int ROWS = 2048;
  private static final VectorSpecies<Long> SPECIES = LongVector.SPECIES_PREFERRED;

  @Param({"0.5", "10", "50", "95"})
  public double selectivity;

  @Param({"ALL", "BITMASK-50"})
  public String selection;

  private Arena arena;
  private MemorySegment values;
  private MemorySegment validity;
  private MemorySegment selected;
  private MemorySegment out;
  private long constant;

  @Setup(Level.Trial)
  public void open() {
    arena = Arena.ofConfined();
    values = arena.allocate(ROWS * 8L, 64);
    validity = arena.allocate(ROWS / 8, 64);
    selected = arena.allocate(ROWS / 8, 64);
    out = arena.allocate(ROWS / 8, 64);
    Random random = new Random(1249);
    for (int i = 0; i < ROWS; i++) {
      values.set(NativeLayouts.LE_LONG, (long) i << 3, random.nextInt(100_000));
    }
    for (int w = 0; w < ROWS / 64; w++) {
      validity.set(NativeLayouts.LE_LONG, (long) w << 3, random.nextLong() | random.nextLong());
      selected.set(
          NativeLayouts.LE_LONG, (long) w << 3, selection.equals("ALL") ? -1L : random.nextLong());
    }
    constant = (long) (selectivity * 1000);
  }

  @TearDown(Level.Trial)
  public void close() {
    arena.close();
  }

  @Benchmark
  public long scalarWordLoop() {
    final MemorySegment data = values;
    final long c = constant;
    long survivors = 0;
    for (int w = 0; w < ROWS / 64; w++) {
      long bits = 0;
      for (int position = w << 6; position < (w << 6) + 64; position++) {
        long value = data.get(NativeLayouts.LE_LONG, (long) position << 3);
        bits |= (value < c ? 1L : 0L) << position;
      }
      long word =
          bits
              & validity.get(NativeLayouts.LE_LONG, (long) w << 3)
              & selected.get(NativeLayouts.LE_LONG, (long) w << 3);
      out.set(NativeLayouts.LE_LONG, (long) w << 3, word);
      survivors += Long.bitCount(word);
    }
    return survivors;
  }

  @Benchmark
  public long vectorCompare() {
    final MemorySegment data = values;
    final long c = constant;
    final int lanes = SPECIES.length();
    long survivors = 0;
    for (int w = 0; w < ROWS / 64; w++) {
      long bits = 0;
      for (int lane = 0; lane < 64; lane += lanes) {
        LongVector vector =
            LongVector.fromMemorySegment(
                SPECIES, data, ((long) (w << 6) + lane) << 3, ByteOrder.LITTLE_ENDIAN);
        bits |= vector.compare(VectorOperators.LT, c).toLong() << lane;
      }
      long word =
          bits
              & validity.get(NativeLayouts.LE_LONG, (long) w << 3)
              & selected.get(NativeLayouts.LE_LONG, (long) w << 3);
      out.set(NativeLayouts.LE_LONG, (long) w << 3, word);
      survivors += Long.bitCount(word);
    }
    return survivors;
  }
}
