package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;

/**
 * A validated contiguous page range, mirroring native {@code PageRange}: a {@code uint32_t
 * startPageIdx} and {@code uint32_t numPages}, where {@code 0xFFFFFFFF} is {@code INVALID_PAGE_IDX}
 * and marks an absent range with zero pages.
 *
 * <p>Construction checks the impossible cases native arithmetic could only reach through
 * corruption: a start index without an offset, a range that starts at the invalid index, and
 * start-plus-length overflow. Every later page-offset calculation uses these long-width values.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public record PageRange(int startPageIdx, int numPages) {

  /** Native {@code INVALID_PAGE_IDX} ({@code UINT32_MAX}), carried as two's-complement int. */
  public static final int INVALID_PAGE_IDX = -1;

  public PageRange {
    if (numPages < 0) {
      throw new FormatException("page range declares a negative page count " + numPages);
    }
    if (numPages > 0 && startPageIdx == INVALID_PAGE_IDX) {
      throw new FormatException("page range starts at INVALID_PAGE_IDX but declares pages");
    }
    if (startPageIdx != INVALID_PAGE_IDX && startPageIdx < 0) {
      throw new FormatException(
          "page range start index "
              + (startPageIdx & 0xFFFFFFFFL)
              + " exceeds the native page index width");
    }
    if (numPages > 0 && (long) startPageIdx + (numPages - 1) > Integer.MAX_VALUE) {
      throw new FormatException(
          "page range ["
              + (startPageIdx & 0xFFFFFFFFL)
              + ", "
              + ((long) startPageIdx + numPages)
              + ") overflows the native page index width");
    }
  }

  /** The absent range ({@code INVALID_PAGE_IDX}, 0) used for unallocated ranges. */
  public static PageRange absent() {
    return new PageRange(INVALID_PAGE_IDX, 0);
  }

  /** A one-page range anchored at {@code pageIdx}. */
  public static PageRange exact(int pageIdx) {
    return new PageRange(pageIdx, 1);
  }

  /** Whether the range is the absent range. */
  public boolean isAbsent() {
    return startPageIdx == INVALID_PAGE_IDX && numPages == 0;
  }

  /** The first page index outside the range; never overflows for a checked range. */
  public long endPageExclusive() {
    return (long) startPageIdx + numPages;
  }

  /** Whether {@code pageIdx} falls inside the range. */
  public boolean contains(int pageIdx) {
    return !isAbsent() && pageIdx >= startPageIdx && pageIdx < endPageExclusive();
  }

  /**
   * The native {@code PageRange::subrange}: a range over the tail starting {@code newStartPage}
   * pages into this range. The split point must be inside the range.
   */
  public PageRange subrange(int newStartPage) {
    if (newStartPage < 0 || newStartPage > numPages) {
      throw new FormatException(
          "subrange split " + newStartPage + " leaves the " + numPages + "-page range");
    }
    return new PageRange(startPageIdx + newStartPage, numPages - newStartPage);
  }

  /** Renders as {@code [start, start+num)} with the invalid index shown by name. */
  @Override
  public String toString() {
    if (isAbsent()) {
      return "[invalid]";
    }
    long start = startPageIdx & 0xFFFFFFFFL;
    return "[" + start + ", " + endPageExclusive() + ")";
  }
}
