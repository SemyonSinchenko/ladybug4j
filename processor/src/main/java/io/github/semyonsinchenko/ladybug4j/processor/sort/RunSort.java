package io.github.semyonsinchenko.ladybug4j.processor.sort;

import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The per-run sort of an order-by, after native {@code RadixSort} ({@code
 * src/processor/operator/order_by/radix_sort.cpp}):
 *
 * <ol>
 *   <li>a run of at most {@value #INSERTION_ROWS} rows is insertion-sorted with the full comparator
 *       ({@link OrderKeys#compare});
 *   <li>a larger run is LSD radix-sorted over its key bytes through a scratch column of the same
 *       size, skipping byte columns that are constant over the run, as native does;
 *   <li>a linear pass then finds the maximal ranges whose records are equal up to the end of a
 *       string key that is longer than its prefix there, and sorts each such range by binary
 *       insertion with the full comparator from that key on.
 * </ol>
 *
 * Both passes are stable, so ties keep their append order. Nothing is allocated per row: the
 * histograms are one array per sort, and records move with {@link MemorySegment#copy}.
 */
final class RunSort {

  /** Runs up to this size are insertion-sorted. */
  static final int INSERTION_ROWS = 64;

  /** Tie-range rows sorted between cancellation checks. */
  static final int TIE_CHECK_ROWS = 64 * 1024;

  private RunSort() {}

  /**
   * Sorts the {@code run.rows()} records of {@code records}, using {@code scratch}, which holds at
   * least one record and, for a run larger than {@value #INSERTION_ROWS} rows, as many as the run.
   */
  static void sort(SortRun run, MemorySegment records, MemorySegment scratch, Runnable cancel) {
    long rows = run.rows();
    if (rows > Integer.MAX_VALUE) {
      throw new IllegalStateException("a sorted run holds at most 2^31 - 1 rows: " + rows);
    }
    int count = (int) rows;
    if (count <= INSERTION_ROWS) {
      insertionSort(run, records, scratch, 0, count);
      return;
    }
    radixSort(run.keys(), records, scratch, count, cancel);
    if (run.keys().stringKeyCount() > 0) {
      new TieFix(run, records, scratch, cancel).fix(0, count, 0);
    }
  }

  private static void radixSort(
      OrderKeys keys, MemorySegment records, MemorySegment scratch, int count, Runnable cancel) {
    int keyBytes = keys.keyBytes();
    long stride = keys.recordBytes();
    int[] histograms = new int[keyBytes * 256];
    for (long at = 0, end = count * stride; at < end; at += stride) {
      for (int b = 0; b < keyBytes; b++) {
        histograms[(b << 8) | Byte.toUnsignedInt(records.get(ValueLayout.JAVA_BYTE, at + b))]++;
      }
    }
    int[] starts = new int[256];
    MemorySegment source = records;
    MemorySegment target = scratch;
    for (int b = keyBytes - 1; b >= 0; b--) {
      int base = b << 8;
      if (histograms[base | Byte.toUnsignedInt(source.get(ValueLayout.JAVA_BYTE, b))] == count) {
        continue;
      }
      cancel.run();
      int next = 0;
      for (int v = 0; v < 256; v++) {
        starts[v] = next;
        next += histograms[base | v];
      }
      for (long at = 0, end = count * stride; at < end; at += stride) {
        int v = Byte.toUnsignedInt(source.get(ValueLayout.JAVA_BYTE, at + b));
        MemorySegment.copy(source, at, target, starts[v]++ * stride, stride);
      }
      MemorySegment swap = source;
      source = target;
      target = swap;
    }
    if (source != records) {
      MemorySegment.copy(source, 0, records, 0, count * stride);
    }
  }

  /**
   * Stable binary insertion sort of records {@code [from, to)} with the full comparator; record
   * slot 0 of {@code scratch} holds the record being inserted.
   */
  static void insertionSort(
      SortRun run, MemorySegment records, MemorySegment scratch, int from, int to) {
    OrderKeys keys = run.keys();
    long stride = keys.recordBytes();
    RowBuffer store = run.payloads;
    for (int i = from + 1; i < to; i++) {
      // Upper bound among [from, i): the first record that orders after record i.
      int low = from;
      int high = i;
      while (low < high) {
        int middle = (low + high) >>> 1;
        if (keys.compare(records, middle, store, records, i, store) > 0) {
          high = middle;
        } else {
          low = middle + 1;
        }
      }
      if (low == i) {
        continue;
      }
      MemorySegment.copy(records, i * stride, scratch, 0, stride);
      MemorySegment.copy(records, low * stride, records, (low + 1) * stride, (i - low) * stride);
      MemorySegment.copy(scratch, 0, records, low * stride, stride);
    }
  }

  /** The long-string tie-range pass over a radix-sorted run. */
  private static final class TieFix {
    private final SortRun run;
    private final OrderKeys keys;
    private final MemorySegment records;
    private final MemorySegment scratch;
    private final Runnable cancel;
    private final long stride;
    private long sinceCheck;

    TieFix(SortRun run, MemorySegment records, MemorySegment scratch, Runnable cancel) {
      this.run = run;
      this.keys = run.keys();
      this.records = records;
      this.scratch = scratch;
      this.cancel = cancel;
      this.stride = keys.recordBytes();
    }

    /**
     * Fixes records {@code [from, to)}, which are equal before string key {@code stringIndex}:
     * splits them into ranges equal through that key, and sorts a range of long strings fully or
     * descends to the next string key.
     */
    void fix(int from, int to, int stringIndex) {
      if (stringIndex == keys.stringKeyCount() || to - from < 2) {
        return;
      }
      int key = keys.stringKey(stringIndex);
      long end = keys.offset(key) + OrderKeys.orderKeyBytes(ValueForm.UTF8);
      int start = from;
      while (start < to) {
        int stop = start + 1;
        while (stop < to && equalThrough(start, stop, end)) {
          stop++;
        }
        if (stop - start >= 2) {
          if (keys.isLongString(records, start, key)) {
            sinceCheck += stop - start;
            if (sinceCheck >= TIE_CHECK_ROWS) {
              cancel.run();
              sinceCheck = 0;
            }
            insertionSort(run, records, scratch, start, stop);
          } else {
            fix(start, stop, stringIndex + 1);
          }
        }
        start = stop;
      }
    }

    private boolean equalThrough(int a, int b, long end) {
      long aAt = a * stride;
      long bAt = b * stride;
      return MemorySegment.mismatch(records, aAt, aAt + end, records, bAt, bAt + end) < 0;
    }
  }
}
