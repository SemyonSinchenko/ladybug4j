package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.join.MaskBindings;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The morsel dispenser of one node-table scan: native {@code ScanNodeTableSharedState}. One
 * committed node group is one morsel; a table with fewer node groups than {@code maxThreads} is
 * split into row ranges aligned to the chunked-node-group capacity, aiming at {@value
 * #MORSELS_PER_THREAD_TARGET} morsels per thread; with {@code splitEveryTable} every table is, a
 * morsel never spanning a node group, except a table whose semi mask marks few offsets (see {@link
 * #plan(List, int, boolean, MaskBindings, long)}). Tables are visited in plan order. The morsel
 * array is precomputed at creation, bounded by group count times split factor per table, and handed
 * out through one atomic cursor, so every visible offset belongs to exactly one morsel.
 *
 * <p>A pipeline that may expand and has more workers than morsels {@linkplain #split splits} each
 * range into slices: slice {@code j} of {@code n} keeps, of every batch window, the rows of rank
 * {@code [r*j/n, r*(j+1)/n)} among the window's {@code r} visible, semi-masked rows, and the
 * storage scan decodes and filters only those (see {@code NodeTableScan.openRange}). Visibility of
 * one snapshot and semi masks complete before workers start are the same for every slice, so every
 * row belongs to exactly one slice whatever zone maps and predicates each worker applies, and no
 * slice decodes another's rows. A scan with sampled scan predicates is not split: what it emits
 * would depend on which worker sampled which batch.
 *
 * <p>A pipeline whose first extend {@linkplain ScanRelTable#splitsLists splits lists} first
 * {@linkplain #sliceLists replicates} each heavy range, one whose stored list rows exceed a
 * worker's share, once per further list slice of its longest list: the range's own morsel scans the
 * whole range and its extend expands slice 0 of every list (short lists whole), and replica {@code
 * j} scans only the range's long lists' nodes, through the replica mask, and expands their slice
 * {@code j}, so every edge belongs to exactly one morsel whatever the scan selects (a hub's list is
 * split however its node was filtered, and a filter that drops the hubs costs the replicas a masked
 * scan of the hubs only). A scan that may be sliced then slices the ranges' own morsels into about
 * {@link Pipeline#SLICES_PER_WORKER} pieces per worker (see {@code ScanNodeTable.spreadFanOut}).
 */
public final class NodeScanMorsels implements OperatorSharedState {

  /** Native {@code MORSELS_PER_THREAD_TARGET} of {@code scan_node_table.cpp}. */
  public static final int MORSELS_PER_THREAD_TARGET = 8;

  /**
   * Native {@code StorageConfig::CHUNKED_NODE_GROUP_CAPACITY}: {@code min(2048, NODE_GROUP_SIZE)}.
   */
  static final int ALIGNMENT = NativeFormat.CHUNKED_NODE_GROUP_CAPACITY;

  private int[] tableIndexes;
  private long[] starts;
  private long[] ends;
  private int[] slices;
  private int[] sliceCounts;
  private int[] listSlices;
  private int[] listSliceCounts;
  private long listSliceRows = Long.MAX_VALUE;
  private SemiMask[] replicaMasks = new SemiMask[0];
  private final AtomicInteger cursor = new AtomicInteger();
  private MaskBindings masks = MaskBindings.NONE;

  private NodeScanMorsels(int[] tableIndexes, long[] starts, long[] ends) {
    this.tableIndexes = tableIndexes;
    this.starts = starts;
    this.ends = ends;
  }

  public static NodeScanMorsels plan(
      List<NodeTableSource> tables, int maxThreads, boolean splitEveryTable) {
    return plan(tables, maxThreads, splitEveryTable, MaskBindings.NONE, 0);
  }

  /**
   * The morsels of {@code tables}, whose semi masks, complete before the scan's pipeline starts,
   * are {@code masks}: a table whose enabled mask marks fewer than {@code fewMaskedOffsets} offsets
   * is not split by {@code splitEveryTable}, since its masked rows fit one worker's share and a
   * masked morsel skips the unmasked pages anyway, so more morsels add only their fixed cost (LDBC
   * SF1 q02's Post scan: 2,364 masked posts in 8 node groups, 62 morsels at 8 threads with the
   * split, 8 without). The split for fewer node groups than threads still applies. The bindings are
   * attached to the result.
   */
  public static NodeScanMorsels plan(
      List<NodeTableSource> tables,
      int maxThreads,
      boolean splitEveryTable,
      MaskBindings masks,
      long fewMaskedOffsets) {
    int count = 0;
    long[] morselSizes = new long[tables.size()];
    for (int t = 0; t < tables.size(); t++) {
      NodeTableSource table = tables.get(t);
      int groups = table.numNodeGroups();
      boolean everyTable =
          splitEveryTable && maxThreads > 1 && !fewMasked(masks.mask(t), fewMaskedOffsets);
      if (groups > 0 && (groups < maxThreads || everyTable)) {
        long totalRows = 0;
        for (int g = 0; g < groups; g++) {
          totalRows += table.numRowsInNodeGroup(g);
        }
        long target = (long) maxThreads * MORSELS_PER_THREAD_TARGET;
        long size = (totalRows + target - 1) / target;
        size = (size + ALIGNMENT - 1) / ALIGNMENT * ALIGNMENT;
        morselSizes[t] = Math.min(Math.max(size, ALIGNMENT), NativeFormat.NODE_GROUP_SIZE);
      } else {
        morselSizes[t] = NativeFormat.NODE_GROUP_SIZE;
      }
      for (int g = 0; g < groups; g++) {
        long rows = table.numRowsInNodeGroup(g);
        count = Math.addExact(count, (int) ((rows + morselSizes[t] - 1) / morselSizes[t]));
      }
    }
    int[] tableIndexes = new int[count];
    long[] starts = new long[count];
    long[] ends = new long[count];
    int next = 0;
    for (int t = 0; t < tables.size(); t++) {
      NodeTableSource table = tables.get(t);
      for (int g = 0; g < table.numNodeGroups(); g++) {
        long groupStart = (long) g * NativeFormat.NODE_GROUP_SIZE;
        long groupEnd = groupStart + table.numRowsInNodeGroup(g);
        for (long start = groupStart; start < groupEnd; start += morselSizes[t]) {
          tableIndexes[next] = t;
          starts[next] = start;
          ends[next] = Math.min(groupEnd, start + morselSizes[t]);
          next++;
        }
      }
    }
    NodeScanMorsels morsels = new NodeScanMorsels(tableIndexes, starts, ends);
    morsels.masks = masks;
    return morsels;
  }

  /**
   * The first {@code count} explicit morsels {@code [starts[i], ends[i])} of tables {@code
   * tableIndexes[i]}, unsplit, with the bindings attached.
   */
  static NodeScanMorsels ranges(
      int[] tableIndexes, long[] starts, long[] ends, int count, MaskBindings masks) {
    NodeScanMorsels morsels =
        new NodeScanMorsels(
            java.util.Arrays.copyOf(tableIndexes, count),
            java.util.Arrays.copyOf(starts, count),
            java.util.Arrays.copyOf(ends, count));
    morsels.masks = masks;
    return morsels;
  }

  /** Whether {@code mask} is enabled and marks fewer than {@code fewMaskedOffsets} offsets. */
  static boolean fewMasked(SemiMask mask, long fewMaskedOffsets) {
    return mask != null && mask.isEnabled() && mask.getNumMaskedNodes() < fewMaskedOffsets;
  }

  /**
   * Splits the ranges into slices when there are fewer than {@code workers}: about {@link
   * Pipeline#SLICES_PER_WORKER} slices per worker, each range into at most {@code rows /
   * minimumRows} slices, where under a table's semi mask {@code rows} are the range's masked
   * offsets, the only rows the slices emit. Called once, after the masks are complete and before
   * any worker starts.
   */
  public void split(int workers, int minimumRows) {
    split(workers, minimumRows, workers);
  }

  /**
   * Splits the ranges like {@link #split(int, int)} while there are fewer than {@code belowRanges}
   * morsels: a pipeline whose first extend fans out far splits until about {@link
   * Pipeline#SLICES_PER_WORKER} pieces per worker, so a few ranges whose nodes own most of the
   * edges do not leave the other workers idle. After {@link #sliceLists}, only the ranges' own
   * morsels (list slice 0) are split, each slice expanding slice 0 of its nodes' lists; the
   * replicas stay whole.
   */
  public void split(int workers, int minimumRows, int belowRanges) {
    int count = starts.length;
    if (count == 0 || count >= belowRanges || slices != null) {
      return;
    }
    int own = 0;
    for (int m = 0; m < count; m++) {
      own += listSlice(m) == 0 ? 1 : 0;
    }
    long target = (long) workers * Pipeline.SLICES_PER_WORKER;
    long perRange = (target + own - 1) / own;
    int total = 0;
    int[] counts = new int[count];
    for (int m = 0; m < count; m++) {
      if (listSlice(m) > 0) {
        counts[m] = 1;
      } else {
        SemiMask mask = masks.mask(tableIndexes[m]);
        long rows = mask == null ? ends[m] - starts[m] : mask.countMasked(starts[m], ends[m]);
        long bySize = Math.max(1, rows / minimumRows);
        counts[m] = (int) Math.min(perRange, bySize);
      }
      total = Math.addExact(total, counts[m]);
    }
    if (total == count) {
      return;
    }
    int[] newTables = new int[total];
    long[] newStarts = new long[total];
    long[] newEnds = new long[total];
    int[] newSlices = new int[total];
    int[] newCounts = new int[total];
    int[] newListSlices = listSlices == null ? null : new int[total];
    int[] newListCounts = listSlices == null ? null : new int[total];
    int next = 0;
    for (int m = 0; m < count; m++) {
      for (int j = 0; j < counts[m]; j++) {
        newTables[next] = tableIndexes[m];
        newStarts[next] = starts[m];
        newEnds[next] = ends[m];
        newSlices[next] = j;
        newCounts[next] = counts[m];
        if (newListSlices != null) {
          newListSlices[next] = listSlices[m];
          newListCounts[next] = listSliceCounts[m];
        }
        next++;
      }
    }
    tableIndexes = newTables;
    starts = newStarts;
    ends = newEnds;
    slices = newSlices;
    sliceCounts = newCounts;
    listSlices = newListSlices;
    listSliceCounts = newListCounts;
  }

  /**
   * The fewest stored list rows a range must hold to be split into list slices: below it a replica
   * per worker costs more in repeated range scans than it spreads.
   */
  public static final long LIST_SPLIT_MIN_ROWS = 1L << 18;

  /**
   * The rows of one list slice: a list longer than this is cut into one slice per this many rows
   * begun, at most one per worker (see {@code RelTableScan.listSlices}).
   */
  public static final long LIST_SLICE_ROWS = 1L << 13;

  /**
   * Whether a range of {@code rows} stored list rows out of {@code total} is heavy for {@code
   * workers}: its rows reach {@link #LIST_SPLIT_MIN_ROWS} and exceed one worker's share.
   */
  public static boolean heavy(long rows, long total, int workers) {
    return rows >= LIST_SPLIT_MIN_ROWS && rows > total / workers;
  }

  /** Whether {@link #sliceLists} may still replicate ranges: neither split nor sliced yet. */
  boolean maySliceLists(int workers) {
    return workers > 1 && slices == null && listSlices == null;
  }

  /**
   * Replicates range {@code m} {@code rangeSlices[m] - 1} times for list slices of {@code
   * sliceRows} rows, at most {@code workers} per list: the range's own morsel is list slice 0 of
   * {@code rangeSlices[m]} and replica {@code j} list slice {@code j}, which scans through {@code
   * replicaMasks[t]}, the long lists' nodes of table {@code t}; no list of the range has more
   * pieces than its longest, so every piece of every list belongs to one existing slice. Takes
   * ownership of the masks. Called once, before any worker starts, and only when {@link
   * #maySliceLists}.
   */
  void sliceLists(int workers, long sliceRows, int[] rangeSlices, SemiMask[] replicaMasks) {
    int count = starts.length;
    if (rangeSlices.length != count) {
      throw new IllegalArgumentException("range slices for " + rangeSlices.length + " ranges");
    }
    this.replicaMasks = replicaMasks;
    this.listSliceRows = sliceRows;
    int size = 0;
    for (int slicesOfRange : rangeSlices) {
      size = Math.addExact(size, slicesOfRange);
    }
    if (size == count) {
      return;
    }
    int[] newTables = new int[size];
    long[] newStarts = new long[size];
    long[] newEnds = new long[size];
    int[] newSlices = new int[size];
    int[] newCounts = new int[size];
    int next = 0;
    for (int m = 0; m < count; m++) {
      for (int j = 0; j < rangeSlices[m]; j++) {
        newTables[next] = tableIndexes[m];
        newStarts[next] = starts[m];
        newEnds[next] = ends[m];
        newSlices[next] = j;
        newCounts[next] = rangeSlices[m];
        next++;
      }
    }
    tableIndexes = newTables;
    starts = newStarts;
    ends = newEnds;
    listSlices = newSlices;
    listSliceCounts = newCounts;
  }

  /** The replicas' mask of table {@code tableIndex}: its long lists' nodes; null without any. */
  SemiMask replicaMask(int tableIndex) {
    return tableIndex < replicaMasks.length ? replicaMasks[tableIndex] : null;
  }

  /** The rows per list slice of the replicated ranges. */
  long listSliceRows() {
    return listSliceRows;
  }

  /** The end of table {@code tableIndex}'s last range: its node count. */
  long tableEnd(int tableIndex) {
    long end = 0;
    for (int m = 0; m < starts.length; m++) {
      if (tableIndexes[m] == tableIndex) {
        end = Math.max(end, ends[m]);
      }
    }
    return end;
  }

  /** Attaches the semi masks of the scan's tables; set once, before any worker starts. */
  public void bindMasks(MaskBindings masks) {
    this.masks = masks;
  }

  /** The semi masks of the scan's tables. */
  MaskBindings masks() {
    return masks;
  }

  @Override
  public void close() {
    RuntimeException failure = null;
    for (SemiMask mask : replicaMasks) {
      if (mask != null) {
        try {
          mask.close();
        } catch (RuntimeException closeFailure) {
          failure = Cleanup.attach(failure, closeFailure);
        }
      }
    }
    try {
      masks.close();
    } catch (RuntimeException closeFailure) {
      failure = Cleanup.attach(failure, closeFailure);
    }
    if (failure != null) {
      throw failure;
    }
  }

  /** The next morsel's index, or -1 when every morsel was handed out. */
  int next() {
    int index = cursor.getAndIncrement();
    return index < starts.length ? index : -1;
  }

  public int morselCount() {
    return starts.length;
  }

  /**
   * The rows every morsel covers together, before visibility and masks: a masked scan still walks
   * its whole range, skipping the unmasked pages, so its range, not its masked offsets, sizes it.
   */
  public long rows() {
    long rows = 0;
    for (int m = 0; m < starts.length; m++) {
      if (slice(m) == 0 && listSlice(m) == 0) {
        rows += ends[m] - starts[m];
      }
    }
    return rows;
  }

  /** The slice of its range morsel {@code morsel} keeps, 0 for an unsplit range. */
  public int slice(int morsel) {
    return slices == null ? 0 : slices[morsel];
  }

  /** The slices morsel {@code morsel}'s range is split into, 1 for an unsplit range. */
  public int sliceCount(int morsel) {
    return sliceCounts == null ? 1 : sliceCounts[morsel];
  }

  /** The list slice morsel {@code morsel}'s extend expands, 0 for whole lists. */
  int listSlice(int morsel) {
    return listSlices == null ? 0 : listSlices[morsel];
  }

  /** The most list slices of morsel {@code morsel}'s lists, 1 for whole lists. */
  int listSliceCount(int morsel) {
    return listSliceCounts == null ? 1 : listSliceCounts[morsel];
  }

  int tableIndex(int morsel) {
    return tableIndexes[morsel];
  }

  public long start(int morsel) {
    return starts[morsel];
  }

  public long end(int morsel) {
    return ends[morsel];
  }
}
