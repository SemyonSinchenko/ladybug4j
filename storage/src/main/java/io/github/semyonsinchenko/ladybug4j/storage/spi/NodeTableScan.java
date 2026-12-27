package io.github.semyonsinchenko.ladybug4j.storage.spi;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.util.List;

/**
 * One worker's scan of a {@link NodeTableSource}: native {@code NodeTableScanState} for a single
 * worker.
 *
 * <p>Batching is the native one, whichever source serves it: one batch per window of as many
 * offsets as the output chunk's capacity, the execution's vector capacity (native {@code
 * DEFAULT_VECTOR_CAPACITY}), from the start of the opened range inside a node group, holding that
 * window's visible, semi-masked rows densely in ascending offset order; windows with no such row
 * are skipped. Range starts are aligned to the format's chunked-node-group capacity ({@value
 * NativeFormat#CHUNKED_NODE_GROUP_CAPACITY} rows), independent of the vector capacity. Batch
 * vectors follow {@link #vectorLayouts()} in slot order.
 *
 * <p>Lifetime: one scan, one worker ({@code WORKER_LOCAL}); the scan owns its scratch, which {@link
 * #close()} releases. Output chunks belong to the caller.
 */
public interface NodeTableScan extends AutoCloseable {

  /** The execution vector layout per output slot, for building output chunks. */
  List<VectorLayout> vectorLayouts();

  /** The accounting of this scan; counters accumulate across ranges. */
  ScanMetrics metrics();

  /**
   * Positions the scan at the offset range {@code [startOffset, endOffset)}, which must lie inside
   * one node group: the start is aligned to {@value NativeFormat#CHUNKED_NODE_GROUP_CAPACITY} rows
   * and the end is either aligned or the end of its node group. A new scan is positioned at the
   * whole table.
   *
   * @throws IllegalStateException if the scan is closed
   * @throws IllegalArgumentException for an empty, out-of-table, misaligned, or group-crossing
   *     range
   */
  default void openRange(long startOffset, long endOffset) {
    openRange(startOffset, endOffset, 0, 1);
  }

  /**
   * Positions the scan at the offset range {@code [startOffset, endOffset)} as {@link
   * #openRange(long, long)} does, and keeps rank slice {@code slice} of {@code sliceCount} of it:
   * of every batch window, only the rows of rank {@code [r*slice/sliceCount,
   * r*(slice+1)/sliceCount)} among the window's {@code r} visible, semi-masked rows. The ranks are
   * taken before zone maps, scan predicates, or any decode, from the snapshot's visibility and the
   * semi mask alone, so the slices of one range partition its rows whatever predicates each worker
   * applies, and each slice decodes and filters its own rows only.
   *
   * @throws IllegalStateException if the scan is closed
   * @throws IllegalArgumentException for an empty, out-of-table, misaligned, or group-crossing
   *     range, or a slice outside {@code [0, sliceCount)}
   */
  void openRange(long startOffset, long endOffset, int slice, int sliceCount);

  /**
   * Keeps rank slice {@code slice} of {@code sliceCount} of {@code positions[0, count)} in place at
   * its front and returns its length.
   */
  static int keepRankSlice(int[] positions, int count, int slice, int sliceCount) {
    int from = (int) ((long) count * slice / sliceCount);
    int to = (int) ((long) count * (slice + 1) / sliceCount);
    if (from > 0 && to > from) {
      System.arraycopy(positions, from, positions, 0, to - from);
    }
    return to - from;
  }

  /** Rejects a slice outside {@code [0, sliceCount)}. */
  static void checkSlice(String tableName, int slice, int sliceCount) {
    if (sliceCount < 1 || slice < 0 || slice >= sliceCount) {
      throw new IllegalArgumentException(
          tableName + ": rank slice " + slice + " of " + sliceCount + " is outside the range");
    }
  }

  /**
   * Fills {@code output} with the next batch of the opened range and returns whether one was
   * emitted. The chunk's capacity bounds the batch window, and it must carry exactly the vectors of
   * {@link #vectorLayouts()} in slot order.
   */
  boolean next(DataChunk output);

  /**
   * Native {@code NodeTable::lookup}: fills {@code output} with the single row at the table-local
   * node {@code offset}, decoding no other row of its window, and returns whether the row is
   * visible; for a row that is not, {@code output} stays empty. It ignores the scan's semi mask and
   * row filter and leaves the opened range unchanged for {@link #next}. The chunk follows the same
   * contract as for {@link #next}.
   *
   * @throws IllegalStateException if the scan is closed
   * @throws IllegalArgumentException for an offset outside the table
   */
  boolean lookup(long offset, DataChunk output);

  /** Idempotently releases the scan's scratch; later {@link #next} calls fail. */
  @Override
  void close();
}
