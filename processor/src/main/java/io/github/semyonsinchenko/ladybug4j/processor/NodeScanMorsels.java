package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableSource;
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
 */
final class NodeScanMorsels implements OperatorSharedState {

  /** Native {@code MORSELS_PER_THREAD_TARGET} of {@code scan_node_table.cpp}. */
  static final int MORSELS_PER_THREAD_TARGET = 8;

  /**
   * Native {@code StorageConfig::CHUNKED_NODE_GROUP_CAPACITY}: {@code min(2048, NODE_GROUP_SIZE)}.
   */
  static final int ALIGNMENT = NativeFormat.CHUNKED_NODE_GROUP_CAPACITY;

  private final int[] tableIndexes;
  private final long[] starts;
  private final long[] ends;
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

  /** The rows every morsel covers together, before visibility and masks. */
  long rows() {
    long rows = 0;
    for (int m = 0; m < starts.length; m++) {
      rows += ends[m] - starts[m];
    }
    return rows;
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
