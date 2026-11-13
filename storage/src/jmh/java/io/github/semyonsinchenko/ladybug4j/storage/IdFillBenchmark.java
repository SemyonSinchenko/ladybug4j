package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Change 124.9 Phase 1 (design D9): the two loop shapes of the node scan's internal-ID fill over a
 * 2048-row contiguous run - the former one-pass fill with two stores per row through the positions,
 * and the table-ID pass plus the {@code start + i} offset run. A smoke measurement of loop shapes,
 * not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class IdFillBenchmark {

  private static final int ROWS = 2048;

  private Arena arena;
  private MemorySegment tableIds;
  private MemorySegment offsets;
  private final int[] positions = new int[ROWS];

  @Setup(Level.Trial)
  public void open() {
    arena = Arena.ofConfined();
    tableIds = arena.allocate(ROWS * 8L);
    offsets = arena.allocate(ROWS * 8L);
    for (int i = 0; i < ROWS; i++) {
      positions[i] = 100 + i;
    }
  }

  @TearDown(Level.Trial)
  public void close() {
    arena.close();
  }

  @Benchmark
  public long interleavedThroughPositions() {
    for (int i = 0; i < ROWS; i++) {
      long at = (long) i << 3;
      tableIds.set(NativeLayouts.LE_LONG, at, 7L);
      offsets.set(NativeLayouts.LE_LONG, at, 4096L + positions[i]);
    }
    return offsets.get(NativeLayouts.LE_LONG, 8);
  }

  @Benchmark
  public long tableIdPassAndIdentityRun() {
    for (int i = 0; i < ROWS; i++) {
      tableIds.set(NativeLayouts.LE_LONG, (long) i << 3, 7L);
    }
    long first = 4096L + positions[0];
    for (int i = 0; i < ROWS; i++) {
      offsets.set(NativeLayouts.LE_LONG, (long) i << 3, first + i);
    }
    return offsets.get(NativeLayouts.LE_LONG, 8);
  }
}
