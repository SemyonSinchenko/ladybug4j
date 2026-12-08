package io.github.semyonsinchenko.ladybug4j.common.spill;

import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * One record batch to write to a spill file, described at the Arrow IPC level: its row count, one
 * field node per schema field in preorder, and one buffer per Arrow buffer slot of those fields in
 * IPC order. Each buffer segment covers exactly the bytes to write, borrowed from the run that is
 * spilled; a slot without a buffer, such as the validity of a field without nulls, is an empty
 * segment. The writer reads the segments and keeps none of them.
 *
 * <p>Lifetime: a borrowed, plan-sized description; the caller keeps the segments' owners open until
 * {@link SpillWriter#write} returns.
 */
public record SpillBatch(long rows, List<FieldNode> nodes, List<MemorySegment> buffers) {

  /** The length and null count of one field of the batch. */
  public record FieldNode(long length, long nullCount) {

    public FieldNode {
      if (length < 0 || nullCount < 0 || nullCount > length) {
        throw new IllegalArgumentException(
            "invalid field node: length " + length + ", null count " + nullCount);
      }
    }
  }

  public SpillBatch {
    if (rows < 0) {
      throw new IllegalArgumentException("negative row count: " + rows);
    }
    nodes = List.copyOf(nodes);
    buffers = List.copyOf(buffers);
  }
}
