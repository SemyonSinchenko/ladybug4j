package io.github.semyonsinchenko.ladybug4j.graph;

import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * Coordinator-only borrowed level ({@code BATCH_LOCAL}). Valid only during LevelSink.level; callers
 * supply reusable output buffers and must copy any result that outlives the callback.
 */
public final class FrontierView {
  private final FrontierRuntime runtime;
  private final int level;
  private final long size;
  private boolean live = true;

  FrontierView(FrontierRuntime runtime, int level, long size) {
    this.runtime = runtime;
    this.level = level;
    this.size = size;
  }

  public int level() {
    check();
    return level;
  }

  public long size() {
    check();
    return size;
  }

  public int fill(int from, ValueVector ids, long[] multiplicities) {
    check();
    return runtime.fill(from, ids, multiplicities, null);
  }

  /** Fills a batch including slot-major state arrays; arrays belong to the caller. */
  public int fill(long from, ValueVector ids, long[] multiplicities, long[][] states) {
    check();
    return runtime.fill(from, ids, multiplicities, states);
  }

  /**
   * Read-only slot buffers in graph node-table index order. Only entries of this frontier have
   * defined values. The segments are borrowed for this callback and must not escape it.
   */
  public List<MemorySegment> state(int slot) {
    check();
    return runtime.state(slot);
  }

  void expire() {
    live = false;
  }

  private void check() {
    if (!live) throw new IllegalStateException("frontier view expired");
  }
}
