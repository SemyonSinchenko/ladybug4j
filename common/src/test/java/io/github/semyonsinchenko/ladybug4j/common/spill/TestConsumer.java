package io.github.semyonsinchenko.ladybug4j.common.spill;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

/**
 * A spillable consumer with the sealed-run shape of the blocking operators: the owner appends
 * chunks of spillable memory to an open run, seals it into an immutable {@link Run}, and checks its
 * grant at each "batch". Every chunk is filled with a value derived from its sequence number, so a
 * run read back from its spill file proves its exact contents.
 */
final class TestConsumer extends SpillableConsumer {

  private static final Schema SCHEMA =
      new Schema(
          List.of(
              new Field("bytes", FieldType.notNullable(new ArrowType.Int(64, true)), List.of())));

  private final QueryMemoryPlan plan;
  private final MemoryScope scope;
  private final List<ScratchBuffers.Allocation> open = new ArrayList<>();
  private final AtomicLong held = new AtomicLong();
  private final AtomicLong openBytes = new AtomicLong();
  private final long growth;
  private long sequence;

  /** A consumer whose batches add at most {@code growth} bytes. */
  TestConsumer(String name, QueryMemoryPlan plan, MemoryScope scope, long growth) {
    super(name);
    this.plan = plan;
    this.scope = scope;
    this.growth = growth;
  }

  @Override
  public long bytes() {
    return held.get();
  }

  @Override
  public long openBytes() {
    return openBytes.get();
  }

  @Override
  public long batchGrowthBytes() {
    return growth;
  }

  /** Appends one chunk of {@code bytes} to the open run; its reservation may spill. */
  void append(long bytes) {
    ScratchBuffers.Allocation chunk =
        ScratchBuffers.allocateSpillable(bytes, plan.governor(), scope);
    long value = ++sequence;
    MemorySegment segment = chunk.segment();
    for (long at = 0; at + 8 <= bytes; at += 8) {
      segment.set(ValueLayout.JAVA_LONG_UNALIGNED, at, value);
    }
    open.add(chunk);
    openBytes.addAndGet(chunk.owner().size());
    held.addAndGet(chunk.owner().size());
  }

  /** One batch: the batch-boundary grant check, then a chunk. */
  void batch(long bytes) {
    checkGrant();
    append(bytes);
  }

  @Override
  protected void seal() {
    if (open.isEmpty()) {
      return;
    }
    addRun(new Run(List.copyOf(open), openBytes.get()));
    open.clear();
    openBytes.set(0);
  }

  /** Seals and drops everything, as an operator does when its state is consumed. */
  void dropAll() {
    seal();
    for (SpillableRun run : runs()) {
      run.drop();
      removeRun(run);
    }
  }

  /** Reads every run back, spilled or not, and returns the sum of its chunk values. */
  long checksum(MemoryGovernor governor) {
    seal();
    long sum = 0;
    for (SpillableRun spillable : runs()) {
      Run run = (Run) spillable;
      if (run.pin() == SpillableRun.Pin.IN_MEMORY) {
        try {
          for (ScratchBuffers.Allocation chunk : run.chunks) {
            sum += chunk.segment().get(ValueLayout.JAVA_LONG_UNALIGNED, 0);
          }
        } finally {
          run.unpin();
        }
      } else {
        try (SpillReader reader = SpillReader.open(run.file())) {
          for (int b = 0; b < run.file().batchCount(); b++) {
            try (SpillReader.Batch batch = reader.read(b, governor, scope)) {
              sum += batch.buffers().get(1).get(ValueLayout.JAVA_LONG_UNALIGNED, 0);
            }
          }
        }
      }
    }
    return sum;
  }

  /** A sealed run of chunks; written one record batch per chunk. */
  final class Run extends SpillableRun {

    final List<ScratchBuffers.Allocation> chunks;
    private final long bytes;

    Run(List<ScratchBuffers.Allocation> chunks, long bytes) {
      this.chunks = chunks;
      this.bytes = bytes;
    }

    @Override
    public long bytes() {
      return bytes;
    }

    @Override
    protected SpillFile writeAndRelease() {
      SpillFile file;
      try (SpillWriter writer =
          plan.directory().newArrowFile("test", SCHEMA, plan.governor().metrics())) {
        for (ScratchBuffers.Allocation chunk : chunks) {
          long rows = chunk.owner().size() / 8;
          writer.write(
              new SpillBatch(
                  rows,
                  List.of(new SpillBatch.FieldNode(rows, 0)),
                  List.of(MemorySegment.NULL, chunk.segment().asSlice(0, rows * 8))));
        }
        file = writer.finish();
      }
      release();
      return file;
    }

    @Override
    protected void release() {
      for (ScratchBuffers.Allocation chunk : chunks) {
        chunk.lease().close();
        chunk.owner().close();
      }
      held.addAndGet(-bytes);
    }
  }
}
