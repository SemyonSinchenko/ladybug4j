package io.github.semyonsinchenko.ladybug4j.function.hash;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import java.lang.foreign.MemorySegment;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * The Vector API internal-ID hash path of {@link VectorHashFunctions}. It is the only class of the
 * hash package that imports {@code jdk.incubator.vector}; callers reach it only behind {@code
 * PlatformSupport.VECTOR_API}, so it is never loaded on a JVM without the module.
 */
final class VectorIdHash {

  private static final VectorSpecies<Long> LONGS = LongVector.SPECIES_PREFERRED;

  private VectorIdHash() {}

  /** The preferred species width in bits on the running machine. */
  static int preferredBits() {
    return LONGS.vectorBitSize();
  }

  /**
   * The vector internal-ID path over rows {@code [from, to)}, or {@code false} when the key may
   * have nulls or the selection is indexed or sparse, before anything is written.
   */
  static boolean hash(VectorView keys, SelectionVector selection, VectorView hashes) {
    if (keys.mayHaveNulls()) {
      return false;
    }
    MemorySegment words = null;
    int from = 0;
    int to = 0;
    switch (selection.form()) {
      case ALL -> {
        from = selection.start();
        to = from + selection.count();
      }
      case BITMASK -> {
        if (selection.selectedCount() * 4 < selection.domainCount()) {
          return false;
        }
        words = selection.bitmaskWords();
        from = 0;
        to = selection.lastPosition() + 1;
      }
      case INDEXED -> {
        return false;
      }
    }
    if (from >= to) {
      return true;
    }
    MemorySegment tableIds = keys.tableIds();
    MemorySegment offsets = keys.idOffsets();
    MemorySegment out = hashes.data();
    long keyBase = (long) keys.base() << 3;
    long outBase = (long) hashes.base() << 3;
    int first = words == null ? from : firstSelected(words);
    long table = tableIds.get(NativeLayouts.LE_LONG, keyBase + ((long) first << 3));
    if (sameTable(tableIds, keyBase, words, from, to, table)) {
      long tableHash = HashDefinitions.hashInteger(table);
      if (words == null) {
        hashAllSingleTable(offsets, out, keyBase, outBase, from, to, tableHash);
      } else {
        hashMaskedSingleTable(offsets, out, keyBase, outBase, words, to, tableHash);
      }
    } else if (words == null) {
      hashAll(tableIds, offsets, out, keyBase, outBase, from, to);
    } else {
      hashMasked(tableIds, offsets, out, keyBase, outBase, words, to);
    }
    return true;
  }

  /** Whether every selected row of {@code [from, to)} has table ID {@code table}. */
  private static boolean sameTable(
      MemorySegment tableIds, long keyBase, MemorySegment words, int from, int to, long table) {
    int lanes = LONGS.length();
    int row = from;
    if (words == null) {
      for (; row + lanes <= to; row += lanes) {
        LongVector tables =
            LongVector.fromMemorySegment(
                LONGS, tableIds, keyBase + ((long) row << 3), NativeLayouts.ORDER);
        if (tables.compare(VectorOperators.NE, table).anyTrue()) {
          return false;
        }
      }
      for (; row < to; row++) {
        if (tableIds.get(NativeLayouts.LE_LONG, keyBase + ((long) row << 3)) != table) {
          return false;
        }
      }
      return true;
    }
    for (; row < to; row += lanes) {
      VectorMask<Long> active = selected(words, row, to);
      LongVector tables =
          LongVector.fromMemorySegment(
              LONGS, tableIds, keyBase + ((long) row << 3), NativeLayouts.ORDER, active);
      if (tables.compare(VectorOperators.NE, table, active).anyTrue()) {
        return false;
      }
    }
    return true;
  }

  private static void hashAllSingleTable(
      MemorySegment offsets,
      MemorySegment out,
      long keyBase,
      long outBase,
      int from,
      int to,
      long tableHash) {
    int lanes = LONGS.length();
    int row = from;
    for (; row + lanes <= to; row += lanes) {
      long at = (long) row << 3;
      murmur(LongVector.fromMemorySegment(LONGS, offsets, keyBase + at, NativeLayouts.ORDER))
          .lanewise(VectorOperators.XOR, tableHash)
          .intoMemorySegment(out, outBase + at, NativeLayouts.ORDER);
    }
    for (; row < to; row++) {
      long at = (long) row << 3;
      out.set(
          NativeLayouts.LE_LONG,
          outBase + at,
          HashDefinitions.hashInteger(offsets.get(NativeLayouts.LE_LONG, keyBase + at))
              ^ tableHash);
    }
  }

  private static void hashAll(
      MemorySegment tableIds,
      MemorySegment offsets,
      MemorySegment out,
      long keyBase,
      long outBase,
      int from,
      int to) {
    int lanes = LONGS.length();
    int row = from;
    for (; row + lanes <= to; row += lanes) {
      long at = (long) row << 3;
      murmur(LongVector.fromMemorySegment(LONGS, offsets, keyBase + at, NativeLayouts.ORDER))
          .lanewise(
              VectorOperators.XOR,
              murmur(
                  LongVector.fromMemorySegment(LONGS, tableIds, keyBase + at, NativeLayouts.ORDER)))
          .intoMemorySegment(out, outBase + at, NativeLayouts.ORDER);
    }
    for (; row < to; row++) {
      long at = (long) row << 3;
      out.set(
          NativeLayouts.LE_LONG,
          outBase + at,
          HashDefinitions.hashInternalId(
              tableIds.get(NativeLayouts.LE_LONG, keyBase + at),
              offsets.get(NativeLayouts.LE_LONG, keyBase + at)));
    }
  }

  private static void hashMaskedSingleTable(
      MemorySegment offsets,
      MemorySegment out,
      long keyBase,
      long outBase,
      MemorySegment words,
      int to,
      long tableHash) {
    int lanes = LONGS.length();
    for (int row = 0; row < to; row += lanes) {
      VectorMask<Long> active = selected(words, row, to);
      long at = (long) row << 3;
      murmur(
              LongVector.fromMemorySegment(
                  LONGS, offsets, keyBase + at, NativeLayouts.ORDER, active))
          .lanewise(VectorOperators.XOR, tableHash)
          .intoMemorySegment(out, outBase + at, NativeLayouts.ORDER, active);
    }
  }

  private static void hashMasked(
      MemorySegment tableIds,
      MemorySegment offsets,
      MemorySegment out,
      long keyBase,
      long outBase,
      MemorySegment words,
      int to) {
    int lanes = LONGS.length();
    for (int row = 0; row < to; row += lanes) {
      VectorMask<Long> active = selected(words, row, to);
      long at = (long) row << 3;
      murmur(
              LongVector.fromMemorySegment(
                  LONGS, offsets, keyBase + at, NativeLayouts.ORDER, active))
          .lanewise(
              VectorOperators.XOR,
              murmur(
                  LongVector.fromMemorySegment(
                      LONGS, tableIds, keyBase + at, NativeLayouts.ORDER, active)))
          .intoMemorySegment(out, outBase + at, NativeLayouts.ORDER, active);
    }
  }

  /**
   * The rows of {@code [row, row + lanes)} the bitmask selects. Lane counts divide 64 and bitmask
   * rows start at 0, so a vector never spans two words; bits at or past the domain are clear.
   */
  private static VectorMask<Long> selected(MemorySegment words, int row, int to) {
    long word = words.get(NativeLayouts.LE_LONG, (long) (row >>> 6) << 3);
    return VectorMask.fromLong(LONGS, word >>> (row & 63));
  }

  private static int firstSelected(MemorySegment words) {
    for (int w = 0; ; w++) {
      long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
      if (word != 0) {
        return (w << 6) + Long.numberOfTrailingZeros(word);
      }
    }
  }

  /** {@link HashDefinitions#hashInteger} lane-wise. */
  private static LongVector murmur(LongVector value) {
    LongVector v = value.lanewise(VectorOperators.XOR, value.lanewise(VectorOperators.LSHR, 32));
    v = v.mul(NativeFormat.MURMUR64_MULTIPLIER);
    v = v.lanewise(VectorOperators.XOR, v.lanewise(VectorOperators.LSHR, 32));
    v = v.mul(NativeFormat.MURMUR64_MULTIPLIER);
    return v.lanewise(VectorOperators.XOR, v.lanewise(VectorOperators.LSHR, 32));
  }
}
