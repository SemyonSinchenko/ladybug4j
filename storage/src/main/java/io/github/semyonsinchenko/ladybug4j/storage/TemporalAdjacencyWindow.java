package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.TemporalWindow;

/**
 * The optional range argument of one extend scan ({@link RelTableSource#scan}): the window of one
 * owned range conjunct and, while attached, a pinned {@link TemporalAdjacency} the scan narrows
 * each bound node's edges with. The extend operator attaches it through {@link
 * TemporalAdjacencyStore#attach} once per morsel and releases it before the next; between those
 * calls the scan reads the attached structure for every bound node it begins. Detached, the scan
 * reads every edge.
 *
 * <p>For one bound node the scan asks {@link #beginNode} for the node's in-range positions. They
 * are copied out of the structure into this window's reused heap scratch and sorted ascending in
 * place without allocating ({@link TemporalAdjacency#sortAscending}), so the scan then reads them
 * in native adjacency order through its unchanged visibility, mask, neighbor decode, row filter and
 * property decode steps, and its rows equal the plain extend's. A node with more in-range edges
 * than {@link #POSITION_LIMIT} is read plainly, which keeps the scratch bounded; its rows are the
 * same.
 *
 * <p>A recursive search narrows each bound node by its own range: {@link #setNodeRanges} gives the
 * inclusive range of every bound node of the next batch, and {@link #beginNode} uses a node's own
 * range in place of the fixed bounds until {@link #clearNodeRanges}. A list too short to narrow
 * reads every edge before any range lookup; a longer node whose own range is empty reads no edge.
 *
 * <p>Lifetime: one scan, one worker ({@code WORKER_LOCAL}); it holds at most one pin, released by
 * {@link #release()} or {@link #close()}. The fixed bounds are immutable.
 */
public final class TemporalAdjacencyWindow implements TemporalWindow, AutoCloseable {

  /** The access path of a window that read through its attached structure. */
  public static final String REBUILT = "REBUILT";

  /**
   * The most in-range positions one bound node reads through the structure; a node with more reads
   * every edge. 16,384 positions keep the scratch at 128 KiB, below a G1 humongous object.
   */
  static final int POSITION_LIMIT = 1 << 14;

  /**
   * The shortest list read through the structure. A shorter list decodes contiguously in one codec
   * call per column, which costs less than a binary search, a sort and one decode call per
   * scattered in-range row (measured).
   */
  static final long MIN_NARROWED_LIST = 64;

  /**
   * Lists keeping more than one in this many edges in range read contiguously too: their in-range
   * rows are dense enough that the plain read is cheaper. An AWS gate measured a 1 % window 20-29 %
   * faster and a 10 % window 17-21 % slower than the plain read with a divisor of 8.
   */
  static final long MAX_KEPT_SHARE_DIVISOR = 32;

  private final TemporalAdjacencyBounds bounds;
  private final long minNarrowedList;
  private final long maxKeptShareDivisor;
  private TemporalAdjacency adjacency;
  private String accessPath;
  private long buildNanos;
  private long[] positions = HeapScratch.emptyLongs();
  private int positionCount;
  // Per-node ranges of the current bound batch: ascending node offsets and inclusive bounds.
  private long[] rangeNodes = HeapScratch.emptyLongs();
  private long[] rangeLows = HeapScratch.emptyLongs();
  private long[] rangeHighs = HeapScratch.emptyLongs();
  private int rangeCount;

  public TemporalAdjacencyWindow(TemporalAdjacencyBounds bounds) {
    this(bounds, MIN_NARROWED_LIST, MAX_KEPT_SHARE_DIVISOR);
  }

  /**
   * A window with its own per-node narrowing rule; tests narrow every node with {@code 0} and
   * {@code 1}.
   */
  TemporalAdjacencyWindow(
      TemporalAdjacencyBounds bounds, long minNarrowedList, long maxKeptShareDivisor) {
    if (bounds == null) {
      throw new IllegalArgumentException("bounds");
    }
    this.bounds = bounds;
    this.minNarrowedList = minNarrowedList;
    this.maxKeptShareDivisor = maxKeptShareDivisor;
  }

  /** The window of the owned range conjunct. */
  public TemporalAdjacencyBounds bounds() {
    return bounds;
  }

  /** Whether a pinned structure is attached. */
  public boolean isAttached() {
    return adjacency != null;
  }

  /**
   * The access path of the last attach: {@link #REBUILT}, or {@code SCAN(<reason>)} when the scan
   * reads every edge; {@code null} before the first attach.
   */
  public String accessPath() {
    return accessPath;
  }

  /**
   * The nanoseconds the last attach spent building the structure; zero when it found the structure
   * resident or fell back.
   */
  public long buildNanos() {
    return buildNanos;
  }

  /** The attached structure, or {@code null}. */
  TemporalAdjacency adjacency() {
    return adjacency;
  }

  /** Attaches {@code pinned}, whose residency this window already pinned. */
  void attach(TemporalAdjacency pinned, long nanos) {
    release();
    adjacency = pinned;
    accessPath = REBUILT;
    buildNanos = nanos;
  }

  /** Records that the scan reads every edge until the next attach. */
  void fallBack(String scanAccessPath, long nanos) {
    release();
    accessPath = scanAccessPath;
    buildNanos = nanos;
  }

  /** Unpins the attached structure, if any; idempotent. */
  public void release() {
    TemporalAdjacency attached = adjacency;
    if (attached != null) {
      adjacency = null;
      attached.residency().unpin();
    }
  }

  @Override
  public void close() {
    release();
  }

  /**
   * Begins bound node {@code node}: {@code -1} when the scan reads every edge of the node (no
   * structure attached, a list shorter than the window's minimum (default {@link
   * #MIN_NARROWED_LIST}), more than one in its divisor (default {@link #MAX_KEPT_SHARE_DIVISOR})
   * edges in range, or more than {@link #POSITION_LIMIT}), else the number of in-range positions,
   * now in {@link #positions()} ascending. Records the committed edges outside the window as
   * skipped.
   */
  int beginNode(long node, ScanMetrics metrics) {
    TemporalAdjacency attached = adjacency;
    if (attached == null) {
      return -1;
    }
    long first = attached.entryStart(node);
    long end = attached.entryEnd(node);
    long length = end - first;
    // A short list reads contiguously before any range lookup, so most nodes of a sparse graph
    // pay nothing for per-node ranges (measured on AWS with about 10 edges per node).
    if (length < minNarrowedList) {
      return -1;
    }
    long lowBound = bounds.low();
    long highBound = bounds.high();
    int range =
        rangeCount == 0 ? -1 : java.util.Arrays.binarySearch(rangeNodes, 0, rangeCount, node);
    if (range >= 0) {
      lowBound = rangeLows[range];
      highBound = rangeHighs[range];
    }
    if (range >= 0 && lowBound > highBound) {
      metrics.recordAdjacencyEdgesSkipped(length);
      return 0;
    }
    long low = attached.lowerIndex(first, end, lowBound, highBound);
    long high = attached.upperIndex(low, end, lowBound, highBound);
    long count = high - low;
    if (count > POSITION_LIMIT || count * maxKeptShareDivisor > length) {
      return -1;
    }
    metrics.recordAdjacencyEdgesSkipped(end - first - count);
    int inRange = (int) count;
    positions = HeapScratch.ensure(positions, inRange, POSITION_LIMIT);
    attached.copyPositions(low, high, positions);
    TemporalAdjacency.sortAscending(positions, 0, inRange);
    positionCount = inRange;
    return inRange;
  }

  /**
   * Narrows the bound nodes {@code nodes[0, count)}, ascending and distinct, to the inclusive
   * ranges {@code [lows[i], highs[i]]} until the next call or {@link #clearNodeRanges}; {@code low
   * > high} is an empty range. Copies the arrays into reused scratch, at most {@code limit}
   * entries.
   */
  public void setNodeRanges(long[] nodes, long[] lows, long[] highs, int count, int limit) {
    rangeNodes = HeapScratch.ensure(rangeNodes, count, limit);
    rangeLows = HeapScratch.ensure(rangeLows, count, limit);
    rangeHighs = HeapScratch.ensure(rangeHighs, count, limit);
    System.arraycopy(nodes, 0, rangeNodes, 0, count);
    System.arraycopy(lows, 0, rangeLows, 0, count);
    System.arraycopy(highs, 0, rangeHighs, 0, count);
    rangeCount = count;
  }

  /** Returns every bound node to the fixed bounds. */
  public void clearNodeRanges() {
    rangeCount = 0;
  }

  /** The ascending in-range positions of the node {@link #beginNode} began last. */
  long[] positions() {
    return positions;
  }

  /** The number of valid entries of {@link #positions()}. */
  int positionCount() {
    return positionCount;
  }

  /**
   * The engine temporal window behind {@code value}, or {@code null} for {@code null}.
   *
   * @throws IllegalArgumentException for an implementation this engine did not build
   */
  public static TemporalAdjacencyWindow of(TemporalWindow value) {
    if (value == null || value instanceof TemporalAdjacencyWindow) {
      return (TemporalAdjacencyWindow) value;
    }
    throw new IllegalArgumentException(
        "temporal window not built by this engine: " + value.getClass().getName());
  }
}
