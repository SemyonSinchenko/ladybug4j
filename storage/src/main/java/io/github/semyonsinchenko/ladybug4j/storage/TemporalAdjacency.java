package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A rebuilt, time-ordered adjacency of one stored direction of one inner relationship table,
 * ordered by one orderable property ({@link TemporalAdjacencyKey}). For every bound node it holds
 * that node's committed edges as off-heap primitive arrays sorted by (value, native position): the
 * property's physical value widened to {@code long}, and the edge's native position, the CSR data
 * row of the bound node's group (in-memory sources use their own CSR row). Per-node offsets delimit
 * each node's entries.
 *
 * <p>Nulls sort after every value. A null entry stores {@link Long#MAX_VALUE} as its value and its
 * position with {@link #NULL_POSITION} set, so ordering by (value, flagged position) puts the nulls
 * of a node last, in native order, and a range search never returns them. Positions within one node
 * are distinct, so the order is total and ties of equal values keep native adjacency order.
 *
 * <p>Memory: 16 bytes per entry and 8 per bound node plus one, in {@link RebuildMemory} of the
 * store's {@code DERIVED} governor; no Java object per entry or node.
 *
 * <p>Lifetime: published by its {@link TemporalAdjacencySlot} after validation and immutable
 * afterwards ({@code EXECUTION_GLOBAL}). Readers pin its {@link #residency()} for the duration of a
 * window and read no segment after unpinning; the memory is released once, unpinned, by eviction or
 * store close.
 */
public final class TemporalAdjacency {

  /** The position bit marking a null entry; native positions are below it. */
  static final long NULL_POSITION = 1L << 62;

  private final TemporalAdjacencyKey key;
  private final long boundNodes;
  private final long entries;
  private final MemorySegment offsets;
  private final MemorySegment values;
  private final MemorySegment positions;
  private final RebuiltIndexResidency residency;

  /**
   * Takes ownership of {@code memory}, whose allocations back {@code offsets} ({@code boundNodes +
   * 1} longs), {@code values} and {@code positions} ({@code entries} longs each).
   */
  TemporalAdjacency(
      TemporalAdjacencyKey key,
      RebuildMemory memory,
      MemorySegment offsets,
      MemorySegment values,
      MemorySegment positions,
      long boundNodes,
      long entries) {
    this.key = key;
    this.boundNodes = boundNodes;
    this.entries = entries;
    this.offsets = offsets;
    this.values = values;
    this.positions = positions;
    this.residency = new RebuiltIndexResidency(memory);
  }

  /** The structure's identity. */
  public TemporalAdjacencyKey key() {
    return key;
  }

  /** The bound nodes the structure covers: every row of the direction's bound node table. */
  public long boundNodeCount() {
    return boundNodes;
  }

  /** The entries the structure holds: every committed edge of the direction. */
  public long entryCount() {
    return entries;
  }

  /** The bytes the structure holds in its governor while resident. */
  public long bytes() {
    return residency.bytes();
  }

  /** The pin word readers hold while they read the segments. */
  RebuiltIndexResidency residency() {
    return residency;
  }

  /** The first entry of bound node {@code node}. */
  public long entryStart(long node) {
    checkNode(node);
    return offsets.getAtIndex(ValueLayout.JAVA_LONG, node);
  }

  /** The end (exclusive) of the entries of bound node {@code node}. */
  public long entryEnd(long node) {
    checkNode(node);
    return offsets.getAtIndex(ValueLayout.JAVA_LONG, node + 1);
  }

  /** Whether entry {@code entry} holds a null value. */
  public boolean isNull(long entry) {
    return (positionBits(entry) & NULL_POSITION) != 0;
  }

  /** The physical value of a non-null entry, widened to {@code long}. */
  public long value(long entry) {
    checkEntry(entry);
    return values.getAtIndex(ValueLayout.JAVA_LONG, entry);
  }

  /** The native position of entry {@code entry}, null or not. */
  public long position(long entry) {
    return positionBits(entry) & ~NULL_POSITION;
  }

  /**
   * Writes the native positions of bound node {@code node}'s entries inside {@code bounds} into
   * {@code out[0, count)} in ascending native order and returns {@code count}, for recursive
   * expansion: exactly the committed edges whose value lies in the window, once each.
   *
   * @throws IndexOutOfBoundsException if {@code out} cannot hold them
   */
  public int rangePositions(long node, TemporalAdjacencyBounds bounds, long[] out) {
    long first = entryStart(node);
    long end = entryEnd(node);
    long low = lowerIndex(first, end, bounds);
    long high = upperIndex(low, end, bounds);
    long count = high - low;
    if (count > out.length) {
      throw new IndexOutOfBoundsException(
          "node " + node + " has " + count + " positions in range, more than " + out.length);
    }
    copyPositions(low, high, out);
    sortAscending(out, 0, (int) count);
    return (int) count;
  }

  /** Insertion sort below this many positions. */
  private static final int INSERTION_SORT_MAX = 24;

  /**
   * Sorts the distinct positions {@code a[from, to)} ascending in place without allocating: an
   * already ascending range (positions of a property that grows with insertion order) returns after
   * one pass, short ranges sort by insertion, and longer ones by a quicksort that falls back to
   * heap sort past twice the logarithmic depth. {@link java.util.Arrays#sort(long[], int, int)} is
   * not used because it allocates a run index for ranges that start with an ascending run.
   */
  static void sortAscending(long[] a, int from, int to) {
    int last = to - 1;
    int i = from;
    while (i < last && a[i] < a[i + 1]) {
      i++;
    }
    if (i >= last) {
      return;
    }
    quickSort(a, from, last, 2 * (32 - Integer.numberOfLeadingZeros(to - from)));
  }

  private static void quickSort(long[] a, int low, int high, int depth) {
    while (high - low >= INSERTION_SORT_MAX) {
      if (depth-- == 0) {
        heapSort(a, low, high);
        return;
      }
      int middle = (low + high) >>> 1;
      if (a[middle] < a[low]) {
        swap(a, middle, low);
      }
      if (a[high] < a[low]) {
        swap(a, high, low);
      }
      if (a[high] < a[middle]) {
        swap(a, high, middle);
      }
      long pivot = a[middle];
      int i = low - 1;
      int j = high + 1;
      while (true) {
        do {
          i++;
        } while (a[i] < pivot);
        do {
          j--;
        } while (a[j] > pivot);
        if (i >= j) {
          break;
        }
        swap(a, i, j);
      }
      // Recurse into the smaller side, loop over the larger: the stack stays logarithmic.
      if (j - low < high - j) {
        quickSort(a, low, j, depth);
        low = j + 1;
      } else {
        quickSort(a, j + 1, high, depth);
        high = j;
      }
    }
    for (int k = low + 1; k <= high; k++) {
      long value = a[k];
      int m = k - 1;
      while (m >= low && a[m] > value) {
        a[m + 1] = a[m];
        m--;
      }
      a[m + 1] = value;
    }
  }

  private static void heapSort(long[] a, int low, int high) {
    int count = high - low + 1;
    for (int root = count / 2 - 1; root >= 0; root--) {
      siftDown(a, low, root, count);
    }
    for (int end = count - 1; end > 0; end--) {
      swap(a, low, low + end);
      siftDown(a, low, 0, end);
    }
  }

  private static void siftDown(long[] a, int base, int root, int count) {
    while (true) {
      int child = 2 * root + 1;
      if (child >= count) {
        return;
      }
      if (child + 1 < count && a[base + child] < a[base + child + 1]) {
        child++;
      }
      if (a[base + root] >= a[base + child]) {
        return;
      }
      swap(a, base + root, base + child);
      root = child;
    }
  }

  private static void swap(long[] a, int i, int j) {
    long value = a[i];
    a[i] = a[j];
    a[j] = value;
  }

  /** {@link #quickSort} from a given depth, for tests of the heap-sort fallback. */
  static void sortAscending(long[] a, int from, int to, int depth) {
    if (to - from > 1) {
      quickSort(a, from, to - 1, depth);
    }
  }

  /**
   * The first entry of {@code [from, to)}, one node's entries, whose value is at least the window's
   * low bound; {@code to} when none is. Null entries hold {@link Long#MAX_VALUE} and sort last, so
   * they never precede a non-null value inside the window.
   */
  long lowerIndex(long from, long to, TemporalAdjacencyBounds bounds) {
    return lowerIndex(from, to, bounds.low(), bounds.high());
  }

  /** {@link #lowerIndex(long, long, TemporalAdjacencyBounds)} of the window {@code [low, high]}. */
  long lowerIndex(long from, long to, long lowBound, long highBound) {
    if (lowBound > highBound) {
      return from;
    }
    long target = lowBound;
    long low = from;
    long high = to;
    while (low < high) {
      long middle = (low + high) >>> 1;
      if (values.getAtIndex(ValueLayout.JAVA_LONG, middle) < target) {
        low = middle + 1;
      } else {
        high = middle;
      }
    }
    return low;
  }

  /**
   * The first entry of {@code [from, to)}, the rest of one node's entries from its {@link
   * #lowerIndex}, that lies past the window: a value above the high bound or a null. Both hold from
   * that entry on in (value, flagged position) order.
   */
  long upperIndex(long from, long to, TemporalAdjacencyBounds bounds) {
    return upperIndex(from, to, bounds.low(), bounds.high());
  }

  /** {@link #upperIndex(long, long, TemporalAdjacencyBounds)} of the window {@code [low, high]}. */
  long upperIndex(long from, long to, long lowBound, long highBound) {
    if (lowBound > highBound) {
      return from;
    }
    long target = highBound;
    long low = from;
    long high = to;
    while (low < high) {
      long middle = (low + high) >>> 1;
      if (values.getAtIndex(ValueLayout.JAVA_LONG, middle) <= target
          && (positions.getAtIndex(ValueLayout.JAVA_LONG, middle) & NULL_POSITION) == 0) {
        low = middle + 1;
      } else {
        high = middle;
      }
    }
    return low;
  }

  /**
   * Copies the positions of the non-null entries {@code [from, to)} into {@code out[0, to - from)},
   * in value order; the caller bounds the count by {@code out.length}.
   */
  void copyPositions(long from, long to, long[] out) {
    int count = (int) (to - from);
    MemorySegment.copy(positions, ValueLayout.JAVA_LONG, from << 3, out, 0, count);
  }

  private long positionBits(long entry) {
    checkEntry(entry);
    return positions.getAtIndex(ValueLayout.JAVA_LONG, entry);
  }

  private void checkNode(long node) {
    if (node < 0 || node >= boundNodes) {
      throw new IndexOutOfBoundsException(
          "bound node " + node + " outside the temporal adjacency's " + boundNodes + " nodes");
    }
  }

  private void checkEntry(long entry) {
    if (entry < 0 || entry >= entries) {
      throw new IndexOutOfBoundsException(
          "entry " + entry + " outside the temporal adjacency's " + entries + " entries");
    }
  }
}
