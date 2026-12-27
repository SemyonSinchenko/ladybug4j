package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import java.util.Arrays;

/**
 * The serving order of a captured bound batch: positions sorted by node offset, stable, so
 * duplicate offsets keep their selection order. Every extend scan of the storage read contract
 * serves parents in this order.
 *
 * <p>An already ordered batch costs one pass. Otherwise each entry is packed into one {@code long}
 * as {@code offset << indexBits | index} and the packed keys are sorted as primitives, which keeps
 * the sort {@code O(n log n)} and stable without comparing positions; offsets too wide for the
 * packing take a stable merge sort. Lifetime: one per scan state, used by one worker; its scratch
 * grows to the largest batch served.
 */
final class BoundOffsetOrder {

  private long[] keys = HeapScratch.emptyLongs();
  private long[] offsetsCopy = HeapScratch.emptyLongs();
  private int[] positionsCopy = HeapScratch.emptyInts();

  /** Sorts {@code [0, count)} of {@code offsets} by value, moving each position with its offset. */
  void sort(long[] offsets, int[] positions, int count) {
    if (count < 2) {
      return;
    }
    boolean ordered = true;
    long maxOffset = offsets[0];
    for (int i = 1; i < count; i++) {
      long offset = offsets[i];
      ordered &= offsets[i - 1] <= offset;
      maxOffset = Math.max(maxOffset, offset);
    }
    if (ordered) {
      return;
    }
    positionsCopy = HeapScratch.ensure(positionsCopy, count, Integer.MAX_VALUE);
    System.arraycopy(positions, 0, positionsCopy, 0, count);
    int indexBits = Integer.SIZE - Integer.numberOfLeadingZeros(count - 1);
    if (maxOffset >= 0 && maxOffset <= Long.MAX_VALUE >>> indexBits) {
      sortPacked(offsets, positions, count, indexBits);
    } else {
      offsetsCopy = HeapScratch.ensure(offsetsCopy, count, Integer.MAX_VALUE);
      System.arraycopy(offsets, 0, offsetsCopy, 0, count);
      mergeSort(offsetsCopy, positionsCopy, offsets, positions, 0, count);
    }
  }

  private void sortPacked(long[] offsets, int[] positions, int count, int indexBits) {
    keys = HeapScratch.ensure(keys, count, Integer.MAX_VALUE);
    long[] packed = keys;
    for (int i = 0; i < count; i++) {
      packed[i] = offsets[i] << indexBits | i;
    }
    Arrays.sort(packed, 0, count);
    long indexMask = (1L << indexBits) - 1;
    int[] originalPositions = positionsCopy;
    for (int i = 0; i < count; i++) {
      long key = packed[i];
      offsets[i] = key >>> indexBits;
      positions[i] = originalPositions[(int) (key & indexMask)];
    }
  }

  /**
   * Stable top-down merge sort of {@code [from, to)}: on return {@code targetOffsets} and {@code
   * targetPositions} hold the sorted run; the source arrays hold the same entries on entry and
   * serve as scratch.
   */
  private static void mergeSort(
      long[] sourceOffsets,
      int[] sourcePositions,
      long[] targetOffsets,
      int[] targetPositions,
      int from,
      int to) {
    if (to - from < 2) {
      return;
    }
    int middle = (from + to) >>> 1;
    // Sort each half into the source arrays, then merge them into the target arrays.
    mergeSort(targetOffsets, targetPositions, sourceOffsets, sourcePositions, from, middle);
    mergeSort(targetOffsets, targetPositions, sourceOffsets, sourcePositions, middle, to);
    int left = from;
    int right = middle;
    for (int out = from; out < to; out++) {
      if (right >= to || (left < middle && sourceOffsets[left] <= sourceOffsets[right])) {
        targetOffsets[out] = sourceOffsets[left];
        targetPositions[out] = sourcePositions[left++];
      } else {
        targetOffsets[out] = sourceOffsets[right];
        targetPositions[out] = sourcePositions[right++];
      }
    }
  }
}
