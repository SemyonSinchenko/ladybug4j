package io.github.semyonsinchenko.ladybug4j.processor.sort;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillDirectory;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillFile;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillReader;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillWriter;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableRun;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.SpillRunEvent;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One sealed run of a full sort: its rows in sorted order as physically sorted blocks. Spilling
 * writes one Arrow IPC stream with one record batch per block ({@link SortRun#spillSchema}) and
 * closes the blocks. The merge reads the run block by block: a block in memory directly while the
 * run is pinned, a spilled block through {@link #readBlock}, into a block the reader owns.
 *
 * <p>Threading: the blocks are touched by the thread that claimed the run (to spill it) or pinned
 * it (to read it); the run's state transitions order those accesses.
 */
final class SortedRun extends SpillableRun {

  /** The shape of the sort's blocks, its spill state, and its consumer's resident bytes. */
  static final class Home {
    final OperatorSpill spill;
    final String label;
    final OrderKeys keys;
    final List<VectorLayout> payloadLayouts;
    final List<List<VectorLayout>> listLayouts;
    final int initialRows;
    final AtomicLong residentBytes = new AtomicLong();
    volatile Thread owner;

    public Home(
        OperatorSpill spill,
        String label,
        OrderKeys keys,
        List<VectorLayout> payloadLayouts,
        List<List<VectorLayout>> listLayouts,
        int initialRows) {
      this.spill = spill;
      this.label = label;
      this.keys = keys;
      this.payloadLayouts = List.copyOf(payloadLayouts);
      this.listLayouts = List.copyOf(listLayouts);
      this.initialRows = initialRows;
    }
  }

  private final Home home;
  private final SortRun[] blocks;
  private final long[] blockRows;
  private final long[] blockBytes;
  private final long bytes;
  private final long rows;

  /** A run of {@code blocks}, in memory; it takes them over. */
  SortedRun(Home home, List<SortRun> blocks) {
    this.home = home;
    this.blocks = blocks.toArray(SortRun[]::new);
    this.blockRows = new long[this.blocks.length];
    this.blockBytes = new long[this.blocks.length];
    long total = 0;
    long count = 0;
    for (int b = 0; b < this.blocks.length; b++) {
      blockRows[b] = this.blocks[b].rows();
      blockBytes[b] = this.blocks[b].allocatedBytes();
      total += blockBytes[b];
      count += blockRows[b];
    }
    this.bytes = total;
    this.rows = count;
    home.residentBytes.addAndGet(total);
  }

  /** A run written straight to {@code file} by a merge pass, with blocks of {@code blockRows}. */
  SortedRun(Home home, SpillFile file, long[] blockRows, long bytes) {
    this.home = home;
    this.blocks = new SortRun[blockRows.length];
    this.blockRows = blockRows.clone();
    this.blockBytes = new long[blockRows.length];
    long count = 0;
    for (long block : blockRows) {
      count += block;
    }
    this.rows = count;
    this.bytes = bytes;
    adoptSpilled(file);
  }

  int blockCount() {
    return blocks.length;
  }

  long blockRows(int block) {
    return blockRows[block];
  }

  long rows() {
    return rows;
  }

  /** The largest block's bytes when it was sealed, or the run's bytes over its blocks. */
  long largestBlockBytes() {
    long largest = 0;
    for (long block : blockBytes) {
      largest = Math.max(largest, block);
    }
    return largest == 0 && blocks.length > 0 ? bytes / blocks.length + 1 : largest;
  }

  @Override
  public long bytes() {
    return bytes;
  }

  /** Block {@code block} in memory; valid while the run is pinned and the block not released. */
  SortRun residentBlock(int block) {
    SortRun resident = blocks[block];
    if (resident == null) {
      throw new IllegalStateException("block " + block + " of a sorted run was released");
    }
    return resident;
  }

  /** Closes resident block {@code block} early, as the merge exhausts it; idempotent. */
  void releaseBlock(int block) {
    SortRun resident = blocks[block];
    if (resident != null) {
      blocks[block] = null;
      home.residentBytes.addAndGet(-blockBytes[block]);
      resident.close();
    }
  }

  /**
   * Reads spilled block {@code block} back into a block the caller owns, in a fresh scope under
   * {@code parent}, its bytes leased from {@code governor}.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.spill.SpillException if the file fails its
   *     checks or cannot be read
   */
  SortRun readBlock(int block, MemoryGovernor governor, MemoryScope parent) {
    MemoryScope scope = parent.createChild("sort-block-" + block, ScopeRole.SINK);
    scope.markSpillable();
    try (SpillReader reader = SpillReader.open(file());
        SpillReader.Batch batch = reader.read(block, governor, scope)) {
      return SortRun.restore(
          home.keys,
          home.payloadLayouts,
          home.listLayouts,
          governor,
          scope,
          home.initialRows,
          batch);
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = Cleanup.close(scope, null);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  @Override
  protected SpillFile writeAndRelease() {
    SpillRunEvent event = PlatformSupport.JFR ? new SpillRunEvent() : null;
    if (event != null) {
      event.begin();
    }
    OperatorSpill spill = home.spill;
    SpillDirectory directory = spill.plan().directory();
    SpillFile file;
    try (SpillWriter writer =
        directory.newFile(
            home.label,
            SortRun.spillSchema(home.keys, home.payloadLayouts, home.listLayouts),
            spill.metrics())) {
      for (int b = 0; b < blocks.length; b++) {
        writer.write(residentBlock(b).describe());
      }
      file = writer.finish();
    }
    RuntimeException failure = closeBlocks();
    home.residentBytes.addAndGet(-bytes);
    spill.recordSpill(event, bytes, rows, Thread.currentThread() != home.owner);
    if (failure != null) {
      throw failure;
    }
    return file;
  }

  @Override
  protected void release() {
    long resident = 0;
    for (int b = 0; b < blocks.length; b++) {
      if (blocks[b] != null) {
        resident += blockBytes[b];
      }
    }
    RuntimeException failure = closeBlocks();
    home.residentBytes.addAndGet(-resident);
    if (failure != null) {
      throw failure;
    }
  }

  private RuntimeException closeBlocks() {
    RuntimeException failure = null;
    for (int b = 0; b < blocks.length; b++) {
      failure = Cleanup.close(blocks[b], failure);
      blocks[b] = null;
    }
    return failure;
  }
}
