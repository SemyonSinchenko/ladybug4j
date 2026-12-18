package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The morsel dispenser of one node-table scan: native {@code ScanNodeTableSharedState}. One
 * committed node group is one morsel; a table with fewer node groups than {@code maxThreads} is
 * split into row ranges aligned to the chunked-node-group capacity, aiming at {@value
 * #MORSELS_PER_THREAD_TARGET} morsels per thread; with {@code splitEveryTable} every table is, a
 * morsel never spanning a node group. Tables are visited in plan order. The morsel array is
 * precomputed at creation, bounded by group count times split factor per table, and handed out
 * through one atomic cursor, so every visible offset belongs to exactly one morsel.
 *
 * <p>A pipeline that may expand and has more workers than morsels {@linkplain #split splits} each
 * range into slices: slice {@code j} of {@code n} decodes the whole range and keeps, of every
 * batch, the selected positions of rank {@code [s*j/n, s*(j+1)/n)} among the batch's {@code s}
 * selected ones. Only a scan without scan predicates or pushed predicates is split: its selection
 * is the visibility of one snapshot and its semi masks, fixed before workers start and the same for
 * every slice, so every selected row belongs to exactly one slice.
 */
final class NodeScanMorsels implements OperatorSharedState {

  /** Native {@code MORSELS_PER_THREAD_TARGET} of {@code scan_node_table.cpp}. */
  static final int MORSELS_PER_THREAD_TARGET = 8;

  /**
   * Native {@code StorageConfig::CHUNKED_NODE_GROUP_CAPACITY}: {@code min(2048, NODE_GROUP_SIZE)}.
   */
  static final int ALIGNMENT = NativeFormat.CHUNKED_NODE_GROUP_CAPACITY;

  private int[] tableIndexes;
  private long[] starts;
  private long[] ends;
  private int[] slices;
  private int[] sliceCounts;
  private final AtomicInteger cursor = new AtomicInteger();
  private MaskBindings masks = MaskBindings.NONE;

  private NodeScanMorsels(int[] tableIndexes, long[] starts, long[] ends) {
    this.tableIndexes = tableIndexes;
    this.starts = starts;
    this.ends = ends;
  }

  static NodeScanMorsels plan(
      List<NodeTableSource> tables, int maxThreads, boolean splitEveryTable) {
    int count = 0;
    long[] morselSizes = new long[tables.size()];
    for (int t = 0; t < tables.size(); t++) {
      NodeTableSource table = tables.get(t);
      int groups = table.numNodeGroups();
      if (groups > 0 && (groups < maxThreads || splitEveryTable)) {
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
    return new NodeScanMorsels(tableIndexes, starts, ends);
  }

  /**
   * Splits the ranges into slices when there are fewer than {@code workers}: about {@link
   * Pipeline#SLICES_PER_WORKER} slices per worker, each range into at most {@code rows /
   * minimumRows} slices, where under a table's semi mask {@code rows} are the range's masked
   * offsets, the only rows the slices emit. Called once, after the masks are complete and before
   * any worker starts.
   */
  void split(int workers, int minimumRows) {
    int count = starts.length;
    if (count == 0 || count >= workers || slices != null) {
      return;
    }
    long target = (long) workers * Pipeline.SLICES_PER_WORKER;
    long perRange = (target + count - 1) / count;
    int total = 0;
    int[] counts = new int[count];
    for (int m = 0; m < count; m++) {
      SemiMask mask = masks.mask(tableIndexes[m]);
      long rows = mask == null ? ends[m] - starts[m] : mask.countMasked(starts[m], ends[m]);
      long bySize = Math.max(1, rows / minimumRows);
      counts[m] = (int) Math.min(perRange, bySize);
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
    int next = 0;
    for (int m = 0; m < count; m++) {
      for (int j = 0; j < counts[m]; j++) {
        newTables[next] = tableIndexes[m];
        newStarts[next] = starts[m];
        newEnds[next] = ends[m];
        newSlices[next] = j;
        newCounts[next] = counts[m];
        next++;
      }
    }
    tableIndexes = newTables;
    starts = newStarts;
    ends = newEnds;
    slices = newSlices;
    sliceCounts = newCounts;
  }

  /** Attaches the semi masks of the scan's tables; set once, before any worker starts. */
  void bindMasks(MaskBindings masks) {
    this.masks = masks;
  }

  /** The semi masks of the scan's tables. */
  MaskBindings masks() {
    return masks;
  }

  @Override
  public void close() {
    masks.close();
  }

  /** The next morsel's index, or -1 when every morsel was handed out. */
  int next() {
    int index = cursor.getAndIncrement();
    return index < starts.length ? index : -1;
  }

  int morselCount() {
    return starts.length;
  }

  /**
   * The rows every morsel covers together, before visibility and masks: a masked scan still walks
   * its whole range, skipping the unmasked pages, so its range, not its masked offsets, sizes it.
   */
  long rows() {
    long rows = 0;
    for (int m = 0; m < starts.length; m++) {
      if (slice(m) == 0) {
        rows += ends[m] - starts[m];
      }
    }
    return rows;
  }

  /** The slice of its range morsel {@code morsel} keeps, 0 for an unsplit range. */
  int slice(int morsel) {
    return slices == null ? 0 : slices[morsel];
  }

  /** The slices morsel {@code morsel}'s range is split into, 1 for an unsplit range. */
  int sliceCount(int morsel) {
    return sliceCounts == null ? 1 : sliceCounts[morsel];
  }

  int tableIndex(int morsel) {
    return tableIndexes[morsel];
  }

  long start(int morsel) {
    return starts[morsel];
  }

  long end(int morsel) {
    return ends[morsel];
  }
}
