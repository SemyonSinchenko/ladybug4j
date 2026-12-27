package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The primary-key index of one in-memory node table, built in this process from its visible rows:
 * integer-like keys as a sorted {@code long[]} with a parallel {@code long[]} of offsets, string
 * keys as row offsets sorted by unsigned UTF-8 bytes. A lookup is a binary search with no
 * allocation; deleted rows are not indexed, so their keys miss.
 */
final class InMemoryPrimaryKey {

  private final InMemoryColumn column;
  private final long[] keys;
  private final long[] offsets;
  private final int[] sortedRows;

  private InMemoryPrimaryKey(InMemoryColumn column, long[] keys, long[] offsets, int[] sortedRows) {
    this.column = column;
    this.keys = keys;
    this.offsets = offsets;
    this.sortedRows = sortedRows;
  }

  /** Builds the index over the visible rows {@code visibleRows[0, count)} in ascending order. */
  static InMemoryPrimaryKey build(InMemoryColumn column, int[] visibleRows, int count) {
    if (column.isString()) {
      Integer[] boxed = new Integer[count];
      for (int i = 0; i < count; i++) {
        boxed[i] = visibleRows[i];
      }
      java.util.Arrays.sort(boxed, (a, b) -> compareRows(column, a, b));
      int[] sorted = new int[count];
      for (int i = 0; i < count; i++) {
        sorted[i] = boxed[i];
      }
      return new InMemoryPrimaryKey(column, null, null, sorted);
    }
    long[][] pairs = new long[count][];
    for (int i = 0; i < count; i++) {
      pairs[i] = new long[] {column.rawValue(visibleRows[i]), visibleRows[i]};
    }
    boolean signed = column.signed();
    java.util.Arrays.sort(
        pairs, (a, b) -> signed ? Long.compare(a[0], b[0]) : Long.compareUnsigned(a[0], b[0]));
    long[] keys = new long[count];
    long[] offsets = new long[count];
    for (int i = 0; i < count; i++) {
      keys[i] = pairs[i][0];
      offsets[i] = pairs[i][1];
    }
    return new InMemoryPrimaryKey(column, keys, offsets, null);
  }

  /** The offset of the visible row holding {@code key}'s value at {@code position}, or -1. */
  long lookup(ValueVector key, int position, IndexReadContext context) {
    context.begin();
    IndexMetrics metrics = context.metrics();
    metrics.setMode(IndexAccessMode.REBUILT);
    if (key.isNull(position)) {
      return -1;
    }
    VectorView view = key.view();
    long found =
        sortedRows != null
            ? findString(view, position, metrics)
            : findValue(view, position, metrics);
    if (found >= 0) {
      metrics.recordEntryReturned();
    }
    return found;
  }

  private long findValue(VectorView view, int position, IndexMetrics metrics) {
    long probe =
        switch (view.layout().byteWidth()) {
          case 1 -> column.signed() ? view.getByte(position) : view.getByte(position) & 0xFFL;
          case 2 -> column.signed() ? view.getShort(position) : view.getShort(position) & 0xFFFFL;
          case 4 -> column.signed() ? view.getInt(position) : view.getInt(position) & 0xFFFF_FFFFL;
          case 8 -> view.getLong(position);
          default ->
              throw new IllegalArgumentException(
                  "primary-key probe of width " + view.layout().byteWidth());
        };
    boolean signed = column.signed();
    int low = 0;
    int high = keys.length - 1;
    while (low <= high) {
      int middle = (low + high) >>> 1;
      metrics.recordKeyComparison();
      int order =
          signed ? Long.compare(keys[middle], probe) : Long.compareUnsigned(keys[middle], probe);
      if (order < 0) {
        low = middle + 1;
      } else if (order > 0) {
        high = middle - 1;
      } else {
        return offsets[middle];
      }
    }
    return -1;
  }

  private long findString(VectorView view, int position, IndexMetrics metrics) {
    MemorySegment data = view.data();
    long start = view.utf8Start(position);
    long length = view.utf8End(position) - start;
    byte[] bytes = column.utf8Bytes();
    int low = 0;
    int high = sortedRows.length - 1;
    while (low <= high) {
      int middle = (low + high) >>> 1;
      metrics.recordKeyComparison();
      int row = sortedRows[middle];
      int rowStart = column.utf8Start(row);
      int rowLength = column.utf8End(row) - rowStart;
      int order = 0;
      long common = Math.min(rowLength, length);
      for (int i = 0; i < common && order == 0; i++) {
        order =
            Integer.compare(
                bytes[rowStart + i] & 0xFF, data.get(ValueLayout.JAVA_BYTE, start + i) & 0xFF);
      }
      if (order == 0) {
        order = Long.compare(rowLength, length);
      }
      if (order < 0) {
        low = middle + 1;
      } else if (order > 0) {
        high = middle - 1;
      } else {
        return row;
      }
    }
    return -1;
  }

  private static int compareRows(InMemoryColumn column, int a, int b) {
    byte[] bytes = column.utf8Bytes();
    return java.util.Arrays.compareUnsigned(
        bytes,
        column.utf8Start(a),
        column.utf8End(a),
        bytes,
        column.utf8Start(b),
        column.utf8End(b));
  }
}
