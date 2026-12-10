package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;

/**
 * Sorts a batch's selected positions by the internal IDs at those positions, in native {@code
 * internalID_t::operator<} order (table ID, then offset): the intersect build's per-tuple list sort
 * (native {@code sortSelectedPos}). The keys are read once into the caller's scratch, then sorted
 * in place together with the positions, so a sort allocates nothing.
 */
final class IdListSort {

  private static final int INSERTION_CUTOFF = 16;

  private IdListSort() {}

  /**
   * Reorders {@code positions[0..count)} so that the IDs of {@code ids} at them ascend; {@code
   * tableIds} and {@code offsets} are scratch of at least {@code count} entries. Equal IDs keep no
   * particular order. Already ascending input is detected in one pass and left as it is.
   */
  static void sort(int[] positions, int count, VectorView ids, long[] tableIds, long[] offsets) {
    boolean sorted = true;
    for (int i = 0; i < count; i++) {
      int position = positions[i];
      tableIds[i] = ids.tableIdAt(position);
      offsets[i] = ids.offsetAt(position);
      if (sorted && i > 0 && less(tableIds[i], offsets[i], tableIds[i - 1], offsets[i - 1])) {
        sorted = false;
      }
    }
    if (!sorted) {
      quicksort(positions, tableIds, offsets, 0, count - 1);
    }
  }

  static boolean less(long leftTable, long leftOffset, long rightTable, long rightOffset) {
    return leftTable < rightTable || (leftTable == rightTable && leftOffset < rightOffset);
  }

  /** Sorts {@code [low, high]}, recursing into the smaller side so the depth stays logarithmic. */
  private static void quicksort(int[] positions, long[] tables, long[] offsets, int low, int high) {
    while (high - low >= INSERTION_CUTOFF) {
      int middle = low + (high - low) / 2;
      long pivotTable = tables[middle];
      long pivotOffset = offsets[middle];
      int i = low;
      int j = high;
      while (i <= j) {
        while (less(tables[i], offsets[i], pivotTable, pivotOffset)) {
          i++;
        }
        while (less(pivotTable, pivotOffset, tables[j], offsets[j])) {
          j--;
        }
        if (i <= j) {
          swap(positions, tables, offsets, i, j);
          i++;
          j--;
        }
      }
      if (j - low < high - i) {
        quicksort(positions, tables, offsets, low, j);
        low = i;
      } else {
        quicksort(positions, tables, offsets, i, high);
        high = j;
      }
    }
    insertionSort(positions, tables, offsets, low, high);
  }

  private static void insertionSort(
      int[] positions, long[] tables, long[] offsets, int low, int high) {
    for (int i = low + 1; i <= high; i++) {
      int position = positions[i];
      long table = tables[i];
      long offset = offsets[i];
      int j = i - 1;
      while (j >= low && less(table, offset, tables[j], offsets[j])) {
        positions[j + 1] = positions[j];
        tables[j + 1] = tables[j];
        offsets[j + 1] = offsets[j];
        j--;
      }
      positions[j + 1] = position;
      tables[j + 1] = table;
      offsets[j + 1] = offset;
    }
  }

  private static void swap(int[] positions, long[] tables, long[] offsets, int i, int j) {
    int position = positions[i];
    positions[i] = positions[j];
    positions[j] = position;
    long table = tables[i];
    tables[i] = tables[j];
    tables[j] = table;
    long offset = offsets[i];
    offsets[i] = offsets[j];
    offsets[j] = offset;
  }
}
