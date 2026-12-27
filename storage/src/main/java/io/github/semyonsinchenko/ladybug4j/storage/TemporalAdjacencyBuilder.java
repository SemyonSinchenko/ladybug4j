package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;

/**
 * Builds one {@link TemporalAdjacency} from one read snapshot of a {@link RelTableSource}: the
 * exact visible edge count sizes the arrays, then an extend scan projecting the neighbor and the
 * property reads every bound node in ascending offset order through the same decode path as an
 * extend, so the entries are exactly the committed rows a plain extend emits. Each node's entries
 * are then sorted in place by (value, position) and the whole structure is validated before it is
 * returned.
 *
 * <p>Cancellation: {@code cancellation} (the building query's own check) and the store scope are
 * checked every {@link #CANCELLATION_NODES} bound nodes. On any failure every byte is released and
 * nothing is returned.
 *
 * <p>Lifetime: stateless; the scan, its chunks and scope live for one build. The structure's memory
 * comes from {@code governor} (the store's {@code DERIVED} governor), and so does the build's scan
 * scratch.
 */
final class TemporalAdjacencyBuilder {

  /** Bound nodes between two cancellation checks of a build. */
  static final int CANCELLATION_NODES = 4096;

  /**
   * Bound nodes per captured batch of the build's scan, and the rows of its output chunk. A build
   * runs for the store, not as a part of the requesting execution, so it has no execution vector
   * capacity; its batch is the native default, a storage constant (as {@link
   * IndexRebuilder#SCAN_BATCH_ROWS}).
   */
  private static final int BOUND_BATCH = 2048;

  /** Node ranges at most this long sort by insertion. */
  private static final int INSERTION_SORT_MAX = 16;

  private final TemporalAdjacencyKey key;
  private final RelTableSource source;
  private final int width;
  private final long entries;
  private final MemorySegment offsets;
  private final MemorySegment values;
  private final MemorySegment positions;
  // The next entry to write, the first bound node whose offset is not written yet, and the last
  // position written for the current node.
  private long cursor;
  private long nextNode;
  private long lastPosition = -1;

  private TemporalAdjacencyBuilder(
      TemporalAdjacencyKey key,
      RelTableSource source,
      int width,
      long entries,
      MemorySegment offsets,
      MemorySegment values,
      MemorySegment positions) {
    this.key = key;
    this.source = source;
    this.width = width;
    this.entries = entries;
    this.offsets = offsets;
    this.values = values;
    this.positions = positions;
  }

  /**
   * Builds the structure of {@code key} over {@code source}, which must store the key's direction
   * and hold a supported property ({@link TemporalAdjacencyStore#valueWidth}).
   *
   * @throws IndexRebuildDeniedException if the governor denies the structure's memory
   * @throws FormatException if the source's rows disagree with its counts or are out of order
   */
  static TemporalAdjacency build(
      TemporalAdjacencyKey key,
      RelTableSource source,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope storeScope,
      Runnable cancellation) {
    int width = TemporalAdjacencyStore.valueWidth(source.columnType(key.propertyColumnId()));
    if (width == 0) {
      throw new IllegalArgumentException(
          source.tableName() + ": column " + key.propertyColumnId() + " is not orderable");
    }
    RelDirection direction = key.direction();
    long boundNodes = source.boundRowCount(direction);
    long entries =
        source.count(snapshot, new GovernedMemory(governor, storeScope), direction, 0, boundNodes);
    String name = source.tableName() + " " + direction.lowerName() + " temporal adjacency";
    RebuildMemory memory = new RebuildMemory(governor, name);
    try {
      MemorySegment offsets = memory.allocateLongArray(boundNodes + 1, name + " offsets").segment();
      MemorySegment values = memory.allocateLongArray(entries, name + " values").segment();
      MemorySegment positions = memory.allocateLongArray(entries, name + " positions").segment();
      TemporalAdjacencyBuilder builder =
          new TemporalAdjacencyBuilder(key, source, width, entries, offsets, values, positions);
      try (MemoryScope scope = MemoryScope.create(name + " build", ScopeRole.WORKER)) {
        builder.fill(snapshot, governor, scope, storeScope, cancellation, boundNodes);
      }
      if (builder.cursor != entries) {
        throw new FormatException(
            source.tableName()
                + " "
                + direction.lowerName()
                + ": extend read "
                + builder.cursor
                + " committed edges, the visible count is "
                + entries);
      }
      builder.sortNodes(storeScope, cancellation, boundNodes);
      validate(
          source,
          direction,
          offsets,
          values,
          positions,
          boundNodes,
          entries,
          storeScope,
          cancellation);
      return new TemporalAdjacency(key, memory, offsets, values, positions, boundNodes, entries);
    } catch (RuntimeException | Error failure) {
      try {
        memory.close();
      } catch (RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  /** Reads every bound node's committed rows into the arrays, node offsets ascending. */
  private void fill(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope,
      MemoryScope storeScope,
      Runnable cancellation,
      long boundNodes) {
    RelDirection direction = key.direction();
    long boundTableId = direction.boundTableId(source.srcTableId(), source.dstTableId());
    try (RelTableScan scan =
            source.scan(
                snapshot,
                direction,
                List.of(0, key.propertyColumnId()),
                null,
                null,
                null,
                new GovernedMemory(governor, scope));
        DataChunk bound = DataChunk.create(BOUND_BATCH, governor, scope);
        DataChunk out = DataChunk.create(BOUND_BATCH, governor, scope)) {
      bound.setVector(
          0,
          ValueVector.allocate(
              VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope));
      List<VectorLayout> layouts = scan.vectorLayouts();
      for (int slot = 0; slot < layouts.size(); slot++) {
        out.setVector(
            slot,
            ValueVector.allocate(layouts.get(slot), out.capacity(), out.state(), governor, scope));
      }
      for (long base = 0; base < boundNodes; base += BOUND_BATCH) {
        if ((base & (CANCELLATION_NODES - 1)) == 0) {
          check(storeScope, cancellation);
        }
        int count = (int) Math.min(BOUND_BATCH, boundNodes - base);
        captureBound(bound, boundTableId, base, count);
        scan.init(bound.vector(0));
        while (scan.next(out) >= 0) {
          appendBatch(scan, out.vector(1).view(), base);
        }
      }
    }
    for (long node = nextNode; node <= boundNodes; node++) {
      offsets.setAtIndex(ValueLayout.JAVA_LONG, node, cursor);
    }
  }

  /** Appends the children of every parent the last batch served; the batch's bound base. */
  private void appendBatch(RelTableScan scan, VectorView view, long base) {
    boolean nullable = view.mayHaveNulls();
    for (int parent = 0; parent < scan.servedParentCount(); parent++) {
      long node = base + scan.servedParentAt(parent);
      if (node >= nextNode) {
        for (long skipped = nextNode; skipped <= node; skipped++) {
          offsets.setAtIndex(ValueLayout.JAVA_LONG, skipped, cursor);
        }
        nextNode = node + 1;
        lastPosition = -1;
      } else if (node != nextNode - 1) {
        throw outOfOrder(node, nextNode - 1);
      }
      int from = (int) scan.prefixOffsetAt(parent);
      int to = (int) scan.prefixOffsetAt(parent + 1);
      if (cursor + (to - from) > entries) {
        throw new FormatException(
            source.tableName()
                + " "
                + key.direction().lowerName()
                + ": extend reads more committed edges than the visible count "
                + entries);
      }
      appendChildren(scan, view, nullable, node, from, to);
    }
  }

  /** Appends children {@code [from, to)} of bound node {@code node}, positions ascending. */
  private void appendChildren(
      RelTableScan scan, VectorView view, boolean nullable, long node, int from, int to) {
    long at = cursor;
    long previous = lastPosition;
    for (int child = from; child < to; child++) {
      long position = scan.childPositionAt(child);
      if (position <= previous || position >= TemporalAdjacency.NULL_POSITION) {
        throw badPosition(node, position, previous);
      }
      previous = position;
      if (nullable && !view.isValid(child)) {
        values.setAtIndex(ValueLayout.JAVA_LONG, at, Long.MAX_VALUE);
        positions.setAtIndex(ValueLayout.JAVA_LONG, at, position | TemporalAdjacency.NULL_POSITION);
      } else {
        values.setAtIndex(
            ValueLayout.JAVA_LONG, at, width == 8 ? view.getLong(child) : view.getInt(child));
        positions.setAtIndex(ValueLayout.JAVA_LONG, at, position);
      }
      at++;
    }
    cursor = at;
    lastPosition = previous;
  }

  /** Sorts every node's entries, checking cancellation as the fill does. */
  private void sortNodes(MemoryScope storeScope, Runnable cancellation, long boundNodes) {
    for (long node = 0; node < boundNodes; node++) {
      if ((node & (CANCELLATION_NODES - 1)) == 0) {
        check(storeScope, cancellation);
      }
      long from = offsets.getAtIndex(ValueLayout.JAVA_LONG, node);
      long to = offsets.getAtIndex(ValueLayout.JAVA_LONG, node + 1);
      if (to - from > 1) {
        sort(values, positions, from, to - 1);
      }
    }
  }

  /** Writes the internal IDs of bound nodes {@code [base, base + count)} into the bound chunk. */
  private static void captureBound(DataChunk bound, long tableId, long base, int count) {
    bound.reset(count);
    ValueVector ids = bound.vector(0);
    VectorView view = ids.openWriteView(0, count);
    for (int i = 0; i < count; i++) {
      view.setId(i, tableId, base + i);
    }
    bound.selectAll(count);
    ids.setBaseAndCount(0, count);
  }

  private static void check(MemoryScope storeScope, Runnable cancellation) {
    cancellation.run();
    IndexCancellation.check(storeScope);
  }

  /**
   * Sorts entries {@code [low, high]} (inclusive) by (value, position): an introspective quicksort
   * with insertion sort for short ranges and heap sort past twice the logarithmic depth, in place
   * on the off-heap arrays. The keys are distinct, so the order is unique.
   */
  static void sort(MemorySegment values, MemorySegment positions, long low, long high) {
    if (isSorted(values, positions, low, high)) {
      return;
    }
    int depth = 2 * (64 - Long.numberOfLeadingZeros(high - low + 1));
    quickSort(values, positions, low, high, depth);
  }

  private static boolean isSorted(
      MemorySegment values, MemorySegment positions, long low, long high) {
    for (long i = low; i < high; i++) {
      if (compare(values, positions, i, i + 1) > 0) {
        return false;
      }
    }
    return true;
  }

  /** The sort loop of {@link #sort} with {@code depth} quicksort levels left; package for tests. */
  static void quickSort(
      MemorySegment values, MemorySegment positions, long low, long high, int depth) {
    while (high - low >= INSERTION_SORT_MAX) {
      if (depth-- == 0) {
        heapSort(values, positions, low, high);
        return;
      }
      long split = partition(values, positions, low, high);
      // Recurse into the smaller side, loop over the larger: the stack stays logarithmic.
      if (split - low < high - split) {
        quickSort(values, positions, low, split, depth);
        low = split + 1;
      } else {
        quickSort(values, positions, split + 1, high, depth);
        high = split;
      }
    }
    insertionSort(values, positions, low, high);
  }

  /**
   * Hoare partition of {@code [low, high]} around the median of its first, middle and last entry;
   * returns {@code split} with every entry of {@code [low, split]} at most every entry of {@code
   * [split + 1, high]}.
   */
  private static long partition(
      MemorySegment values, MemorySegment positions, long low, long high) {
    long middle = (low + high) >>> 1;
    if (compare(values, positions, middle, low) < 0) {
      swap(values, positions, middle, low);
    }
    if (compare(values, positions, high, low) < 0) {
      swap(values, positions, high, low);
    }
    if (compare(values, positions, high, middle) < 0) {
      swap(values, positions, high, middle);
    }
    long pivotValue = values.getAtIndex(ValueLayout.JAVA_LONG, middle);
    long pivotPosition = positions.getAtIndex(ValueLayout.JAVA_LONG, middle);
    long i = low - 1;
    long j = high + 1;
    while (true) {
      do {
        i++;
      } while (compareTo(values, positions, i, pivotValue, pivotPosition) < 0);
      do {
        j--;
      } while (compareTo(values, positions, j, pivotValue, pivotPosition) > 0);
      if (i >= j) {
        return j;
      }
      swap(values, positions, i, j);
    }
  }

  private static void insertionSort(
      MemorySegment values, MemorySegment positions, long low, long high) {
    for (long i = low + 1; i <= high; i++) {
      long value = values.getAtIndex(ValueLayout.JAVA_LONG, i);
      long position = positions.getAtIndex(ValueLayout.JAVA_LONG, i);
      long j = i - 1;
      while (j >= low && compareTo(values, positions, j, value, position) > 0) {
        values.setAtIndex(
            ValueLayout.JAVA_LONG, j + 1, values.getAtIndex(ValueLayout.JAVA_LONG, j));
        positions.setAtIndex(
            ValueLayout.JAVA_LONG, j + 1, positions.getAtIndex(ValueLayout.JAVA_LONG, j));
        j--;
      }
      values.setAtIndex(ValueLayout.JAVA_LONG, j + 1, value);
      positions.setAtIndex(ValueLayout.JAVA_LONG, j + 1, position);
    }
  }

  private static void heapSort(MemorySegment values, MemorySegment positions, long low, long high) {
    long count = high - low + 1;
    for (long root = count / 2 - 1; root >= 0; root--) {
      siftDown(values, positions, low, root, count);
    }
    for (long end = count - 1; end > 0; end--) {
      swap(values, positions, low, low + end);
      siftDown(values, positions, low, 0, end);
    }
  }

  private static void siftDown(
      MemorySegment values, MemorySegment positions, long base, long root, long count) {
    while (true) {
      long child = 2 * root + 1;
      if (child >= count) {
        return;
      }
      if (child + 1 < count && compare(values, positions, base + child, base + child + 1) < 0) {
        child++;
      }
      if (compare(values, positions, base + root, base + child) >= 0) {
        return;
      }
      swap(values, positions, base + root, base + child);
      root = child;
    }
  }

  private static int compare(MemorySegment values, MemorySegment positions, long a, long b) {
    return compareTo(
        values,
        positions,
        a,
        values.getAtIndex(ValueLayout.JAVA_LONG, b),
        positions.getAtIndex(ValueLayout.JAVA_LONG, b));
  }

  private static int compareTo(
      MemorySegment values, MemorySegment positions, long a, long value, long position) {
    int byValue = Long.compare(values.getAtIndex(ValueLayout.JAVA_LONG, a), value);
    return byValue != 0
        ? byValue
        : Long.compare(positions.getAtIndex(ValueLayout.JAVA_LONG, a), position);
  }

  private static void swap(MemorySegment values, MemorySegment positions, long a, long b) {
    long value = values.getAtIndex(ValueLayout.JAVA_LONG, a);
    values.setAtIndex(ValueLayout.JAVA_LONG, a, values.getAtIndex(ValueLayout.JAVA_LONG, b));
    values.setAtIndex(ValueLayout.JAVA_LONG, b, value);
    long position = positions.getAtIndex(ValueLayout.JAVA_LONG, a);
    positions.setAtIndex(ValueLayout.JAVA_LONG, a, positions.getAtIndex(ValueLayout.JAVA_LONG, b));
    positions.setAtIndex(ValueLayout.JAVA_LONG, b, position);
  }

  /**
   * Validates the published shape: offsets start at zero, never decrease and end at the entry
   * count; within each node the keys strictly increase, nulls hold {@link Long#MAX_VALUE}, and
   * every position is non-negative.
   */
  private static void validate(
      RelTableSource source,
      RelDirection direction,
      MemorySegment offsets,
      MemorySegment values,
      MemorySegment positions,
      long boundNodes,
      long entries,
      MemoryScope storeScope,
      Runnable cancellation) {
    if (offsets.getAtIndex(ValueLayout.JAVA_LONG, 0) != 0
        || offsets.getAtIndex(ValueLayout.JAVA_LONG, boundNodes) != entries) {
      throw invalid(source, direction, "offsets do not cover the " + entries + " entries");
    }
    for (long node = 0; node < boundNodes; node++) {
      if ((node & (CANCELLATION_NODES - 1)) == 0) {
        check(storeScope, cancellation);
      }
      long from = offsets.getAtIndex(ValueLayout.JAVA_LONG, node);
      long to = offsets.getAtIndex(ValueLayout.JAVA_LONG, node + 1);
      if (to < from) {
        throw invalid(source, direction, "offsets decrease at node " + node);
      }
      for (long entry = from; entry < to; entry++) {
        long position = positions.getAtIndex(ValueLayout.JAVA_LONG, entry);
        if (position < 0
            || ((position & TemporalAdjacency.NULL_POSITION) != 0
                && values.getAtIndex(ValueLayout.JAVA_LONG, entry) != Long.MAX_VALUE)
            || (entry > from && compare(values, positions, entry - 1, entry) >= 0)) {
          throw invalid(source, direction, "entries of node " + node + " are not ordered");
        }
      }
    }
  }

  private static FormatException invalid(
      RelTableSource source, RelDirection direction, String problem) {
    return new FormatException(
        source.tableName() + " " + direction.lowerName() + " temporal adjacency: " + problem);
  }

  private FormatException outOfOrder(long node, long previous) {
    return new FormatException(
        source.tableName()
            + " "
            + key.direction().lowerName()
            + ": extend served bound node "
            + node
            + " after node "
            + previous);
  }

  private FormatException badPosition(long node, long position, long previous) {
    return new FormatException(
        source.tableName()
            + " "
            + key.direction().lowerName()
            + ": bound node "
            + node
            + " position "
            + position
            + " does not follow position "
            + previous);
  }
}
