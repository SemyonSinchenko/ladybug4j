package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.util.SplittableRandom;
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
 * Change 130 design D2: the semi mask's word loops on governed off-heap words against the heap
 * {@code long[]} words they replace, over a mask of 1 M nodes: masking 64 k scattered offsets, a
 * scan-side probe of every offset, and the window pre-check of 512 morsels. A smoke measurement of
 * loop shapes, not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class SemiMaskBenchmark {

  private static final int NODES = 1 << 20;
  private static final int MASKED = 1 << 16;

  private MemoryScope scope;
  private SemiMask mask;
  private long[] heapWords;
  private final long[] offsets = new long[MASKED];

  @Setup(Level.Trial)
  public void open() {
    scope = MemoryScope.create("semi-mask-benchmark", ScopeRole.QUERY);
    mask = SemiMask.create(NODES - 1, new MemoryGovernor(1L << 30, new MemoryMetrics()), scope);
    heapWords = new long[NODES >>> 6];
    SplittableRandom random = new SplittableRandom(130);
    for (int i = 0; i < MASKED; i++) {
      offsets[i] = random.nextInt(NODES);
      mask.mask(offsets[i]);
      heapWords[(int) (offsets[i] >>> 6)] |= 1L << (offsets[i] & 63);
    }
    mask.enable();
  }

  @TearDown(Level.Trial)
  public void close() {
    mask.close();
    scope.close();
  }

  @Benchmark
  public long offHeapMask() {
    for (long offset : offsets) {
      mask.mask(offset);
    }
    mask.enable();
    return mask.getNumMaskedNodes();
  }

  @Benchmark
  public long heapMask() {
    for (long offset : offsets) {
      heapWords[(int) (offset >>> 6)] |= 1L << (offset & 63);
    }
    long count = 0;
    for (long word : heapWords) {
      count += Long.bitCount(word);
    }
    return count;
  }

  @Benchmark
  public long offHeapProbe() {
    long hits = 0;
    for (long offset = 0; offset < NODES; offset++) {
      if (mask.isMasked(offset)) {
        hits++;
      }
    }
    return hits;
  }

  @Benchmark
  public long heapProbe() {
    long hits = 0;
    for (long offset = 0; offset < NODES; offset++) {
      if ((heapWords[(int) (offset >>> 6)] & (1L << (offset & 63))) != 0) {
        hits++;
      }
    }
    return hits;
  }

  @Benchmark
  public long offHeapWindows() {
    long windows = 0;
    for (long start = 0; start < NODES; start += 2048) {
      if (mask.anyMasked(start, start + 2048)) {
        windows++;
      }
    }
    return windows;
  }
}
