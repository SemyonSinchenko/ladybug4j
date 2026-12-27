package io.github.semyonsinchenko.ladybug4j.storage.spi;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.BoundCapture;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * One worker's extend scan of a {@link RelTableSource} in one direction: native {@code
 * RelTableScanState}.
 *
 * <p>Batching is the native one, whichever source serves it. A captured bound batch is served in
 * ascending node-offset order (stable for duplicates); a batch holds at most the output chunk's
 * capacity, the execution's vector capacity (native {@code DEFAULT_VECTOR_CAPACITY}), of visible,
 * neighbor-masked children, never mixes bound nodes of two node groups, and splits a longer list
 * across batches. Parents without a surviving child are not served. Each batch installs a
 * packed-child-slice descriptor (served parent positions plus prefix offsets) on the output chunk
 * state; batch vectors follow {@link #vectorLayouts()} in slot order.
 *
 * <p>Lifetime: one scan, one worker ({@code WORKER_LOCAL}); the scan owns its scratch, which {@link
 * #close()} releases. Output chunks belong to the caller; the packed descriptor is batch-local and
 * released by the output chunk reset.
 */
public interface RelTableScan extends AutoCloseable {

  /**
   * The execution vector layout per output slot: internal IDs for columns 0 and 1, and the stored
   * layout of each projected property.
   */
  List<VectorLayout> vectorLayouts();

  /** The decode accounting of this scan. */
  ScanMetrics metrics();

  /**
   * Captures one bound batch: a vector of internal IDs of this direction's bound table plus its
   * shared selection. Every offset must be inside the bound table; duplicates are preserved.
   */
  void init(ValueVector bound);

  /**
   * Captures one bound batch as {@link #init(ValueVector)} does, treating null bound IDs and IDs of
   * other node tables as {@code capture} says.
   */
  default void init(ValueVector bound, BoundCapture capture) {
    switch (capture) {
      case STRICT -> init(bound);
      case MATCHING_NON_NULL ->
          throw new UnsupportedOperationException(
              getClass().getSimpleName() + " does not capture matching non-null bound IDs");
    }
  }

  /**
   * Whether this scan captures explicit runs of bound positions through {@link #init(ValueVector,
   * int[], int)}.
   */
  default boolean capturesPositionRuns() {
    return false;
  }

  /**
   * Captures {@code positions[0, count)} of {@code bound} as one bound batch, ignoring the vector's
   * selection: null bound IDs and IDs of other node tables are skipped, as with {@link
   * BoundCapture#MATCHING_NON_NULL}. Parents are served in ascending offset order, equal offsets in
   * the given order, and the served positions and the published parent domain are those of {@code
   * bound}'s chunk. Every position must lie inside the bound vector and {@code count} must not
   * exceed its capacity.
   *
   * @throws UnsupportedOperationException unless {@link #capturesPositionRuns()}
   */
  default void init(ValueVector bound, int[] positions, int count) {
    throw new UnsupportedOperationException(
        getClass().getSimpleName() + " does not capture runs of bound positions");
  }

  /**
   * Writes the visible degree of each bound node {@code start + i}, {@code i < count}, into {@code
   * out} as a little-endian long at index {@code i}, honoring this scan's neighbor mask. A storage
   * that keeps list lengths reads only them where no row of a list is hidden. Called between bound
   * batches, never while one is being expanded.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException if the range
   *     leaves the bound table or a header is corrupt
   */
  void degrees(long start, int count, MemorySegment out);

  /**
   * The visible relationship rows of bound nodes {@code [start, endExclusive)}, honoring this
   * scan's neighbor mask: the sum of what {@link #degrees} would write for the range. A storage
   * that keeps list lengths sums only them where no row of a list is hidden. Called between bound
   * batches, never while one is being expanded.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException if the range
   *     leaves the bound table or a header is corrupt
   */
  long count(long start, long endExclusive);

  /**
   * Narrows every bound node's list, from the next {@link #init} on, to its list slice {@code
   * slice}: a list of {@code d} stored rows is cut into {@code n = listSlices(d, maxSlices,
   * sliceRows)} slices, and slice {@code slice} keeps positions {@code [d * slice / n, d * (slice +
   * 1) / n)}, none when {@code slice >= n}; visibility and filters apply as before. The slices of
   * one list partition its rows, so scans of the same bound nodes with every slice {@code 0 <=
   * slice < maxSlices} expand every edge exactly once, and slice 0 alone expands every list of at
   * most {@code sliceRows} rows whole. {@code (0, 1, any)}, the initial setting, keeps whole lists.
   * Called between bound batches only.
   *
   * @throws IllegalArgumentException unless {@code 0 <= slice < maxSlices} and {@code sliceRows >
   *     0}
   * @throws IllegalStateException for a scan through a temporal adjacency window, whose lists are
   *     never sliced
   */
  void sliceLists(int slice, int maxSlices, long sliceRows);

  /**
   * The slices a list of {@code length} stored rows is cut into by {@link #sliceLists}: one up to
   * {@code sliceRows} rows, else one per {@code sliceRows} rows begun, at most {@code maxSlices}.
   */
  static int listSlices(long length, int maxSlices, long sliceRows) {
    if (length <= sliceRows) {
      return 1;
    }
    long slices = length / sliceRows + (length % sliceRows == 0 ? 0 : 1);
    return (int) Math.min(maxSlices, slices);
  }

  /**
   * Expands the next batch into {@code output} and returns its child count, or {@code -1} when the
   * bound batch is exhausted. Output vectors are dense {@code [0, childCount)} child rows.
   */
  int next(DataChunk output);

  /** The number of parent slices in the last published batch. */
  int servedParentCount();

  /** A copy of the ordered bound-domain positions of the parents served by the last batch. */
  int[] servedParentPositions();

  /** A copy of the monotonic prefix offsets of the last batch, terminal entry included. */
  long[] prefixOffsets();

  /**
   * The bound-domain position of the {@code index}-th parent served by the last batch, without a
   * copy.
   */
  default int servedParentAt(int index) {
    return servedParentPositions()[index];
  }

  /** The {@code index}-th prefix offset of the last batch (terminal entry included), no copy. */
  default long prefixOffsetAt(int index) {
    return prefixOffsets()[index];
  }

  /**
   * The native position of child {@code child} of the last published batch: the CSR data row of its
   * bound node's group for a native source, the source's own CSR row for an in-memory one.
   * Positions of one bound node ascend; a temporal adjacency stores them.
   */
  long childPositionAt(int child);

  /** Idempotently releases the scan's scratch; later batches are never published. */
  @Override
  void close();
}
