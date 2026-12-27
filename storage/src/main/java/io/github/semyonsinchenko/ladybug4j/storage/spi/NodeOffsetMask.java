package io.github.semyonsinchenko.ladybug4j.storage.spi;

/**
 * A semi mask over the table-local offsets of one node table, as a scan reads it: the engine builds
 * it from the other side of a join, and while it is enabled a scan emits only masked offsets. A
 * disabled mask admits every offset. A scan given an enabled mask must apply it: no operator above
 * re-applies it.
 *
 * <p>Lifetime: borrowed for the scan it is given to; the engine owns and closes it.
 */
public interface NodeOffsetMask {

  /** Whether the scan must apply the mask; a disabled mask admits every offset. */
  boolean isEnabled();

  /**
   * Whether offset {@code offset} is masked, that is, admitted; an offset above the mask's range is
   * not.
   *
   * @throws IndexOutOfBoundsException for a negative offset
   */
  boolean isMasked(long offset);

  /** Whether any offset of {@code [start, end)} is masked. */
  boolean anyMasked(long start, long end);

  /** The first masked offset of {@code [start, end)}, or {@code -1} when there is none. */
  long nextMasked(long start, long end);

  /** The number of masked offsets of {@code [start, end)}. */
  long countMasked(long start, long end);
}
