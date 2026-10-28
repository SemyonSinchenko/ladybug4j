package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.lang.foreign.MemorySegment;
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
 * Iterating one 2,048-row selection: random-access {@code nextPosition}, the reusable cursor, and a
 * raw loop over the form's segment, for each form at sparse and dense densities.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class SelectionIterationBenchmark {

  private static final int ROWS = Limits.DEFAULT_VECTOR_CAPACITY;

  @Param({"ALL", "INDEXED", "BITMASK"})
  public SelectionForm form;

  @Param({"10", "90"})
  public int densityPercent;

  private MemoryScope scope;
  private SelectionVector selection;
  private final SelectionCursor cursor = new SelectionCursor();

  @Setup(Level.Trial)
  public void setUp() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("bench", ScopeRole.WORKER);
    SplittableRandom random = new SplittableRandom(15);
    int[] chosen = new int[ROWS];
    int count = 0;
    for (int row = 0; row < ROWS; row++) {
      if (random.nextInt(100) < densityPercent) {
        chosen[count++] = row;
      }
    }
    int[] positions = java.util.Arrays.copyOf(chosen, count);
    long[] words = new long[ROWS / 64];
    for (int position : positions) {
      words[position >>> 6] |= 1L << (position & 63);
    }
    selection =
        switch (form) {
          // An ALL selection of the same count: contiguous rows at the start of the domain.
          case ALL -> SelectionVector.all(0, count);
          case INDEXED -> SelectionVector.indexed(positions, ROWS, governor, scope);
          case BITMASK -> SelectionVector.bitmask(words, count, ROWS, governor, scope);
        };
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    selection.close();
    scope.close();
  }

  @Benchmark
  public long nextPosition() {
    long sum = 0;
    for (int row = selection.nextPosition(0); row >= 0; row = selection.nextPosition(row + 1)) {
      sum += row;
    }
    return sum;
  }

  @Benchmark
  public long cursor() {
    long sum = 0;
    cursor.reset(selection);
    for (int row = cursor.next(); row >= 0; row = cursor.next()) {
      sum += row;
    }
    return sum;
  }

  @Benchmark
  public long rawSegment() {
    long sum = 0;
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          sum += row;
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          sum += positions.getAtIndex(NativeLayouts.LE_INT, i);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (selection.domainCount() + 63) >>> 6;
        for (int w = 0; w < wordCount; w++) {
          long word = words.getAtIndex(NativeLayouts.LE_LONG, w);
          while (word != 0) {
            sum += (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
          }
        }
      }
    }
    return sum;
  }
}
