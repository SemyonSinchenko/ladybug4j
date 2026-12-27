package io.github.semyonsinchenko.ladybug4j.storage.model;

import java.lang.foreign.MemorySegment;

/**
 * A scan-predicate stage over one {@code STRING} slot that a node scan can evaluate on the stored
 * value bytes where they lie, without copying them into the slot's vector first. The predicate
 * never raises and a null value never passes.
 *
 * <p>Lifetime: worker-local, owned by the {@link ScanRowFilter} that returned it. {@code bytes} is
 * borrowed for the duration of one {@link #filter} call only (a pinned dictionary page or decode
 * scratch); an implementation never keeps it.
 */
public interface StringRangePredicate {

  /**
   * Evaluates the rows {@code [from, to)} whose validity bit (from bit {@code validityBase} of
   * {@code validity}) is set. Row {@code row}'s value is the bytes {@code [start - bytesStart, end
   * - bytesStart)} of {@code bytes}, where {@code start} and {@code end} are the little-endian
   * longs at byte offsets {@code row * 16} and {@code row * 16 + 8} of {@code ranges}; the caller
   * guarantees every such value lies inside {@code bytes}. Appends the passing rows' indices in
   * ascending order to {@code kept} from index {@code passing} and returns the new count.
   */
  int filter(
      MemorySegment bytes,
      long bytesStart,
      MemorySegment ranges,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      int[] kept,
      int passing);
}
