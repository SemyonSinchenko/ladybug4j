package io.github.semyonsinchenko.ladybug4j.storage;

import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The decoded segments of one chunked group's flat column chunks, built by the first scan that
 * opens a column and shared by every later scan for the database's lifetime (change 130.1). A
 * segment holds no scan state, so sharing it is safe; the first published list wins a race, and a
 * losing scan uses the winner's. Bounded by the group's chunk count. Accessed when a scan opens a
 * column, never per value.
 *
 * <p>Lifetime: the chunked group's ({@code DATABASE_LIFETIME}).
 */
final class SegmentCache {

  private final AtomicReferenceArray<List<Column.Segment>> segments;

  SegmentCache(int columns) {
    this.segments = new AtomicReferenceArray<>(columns);
  }

  /** The shared segments of column {@code column}, or {@code null} before a scan built them. */
  List<Column.Segment> get(int column) {
    return segments.get(column);
  }

  /**
   * Publishes {@code built} for {@code column} unless a scan did first; returns the shared list.
   */
  List<Column.Segment> publish(int column, List<Column.Segment> built) {
    return segments.compareAndSet(column, null, built) ? built : segments.get(column);
  }
}
