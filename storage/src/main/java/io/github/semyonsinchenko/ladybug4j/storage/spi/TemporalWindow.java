package io.github.semyonsinchenko.ladybug4j.storage.spi;

import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;

/**
 * The time range an extend with a window predicate reads, given to {@link RelTableSource#scan}. The
 * engine builds it and may attach a temporal adjacency it derived over the table; a source may
 * narrow each bound node's edges to the range or ignore the window, since the extend's row filter
 * still holds the owned predicate.
 *
 * <p>Lifetime: borrowed for the scan; the engine owns and closes it.
 */
public interface TemporalWindow {

  /** The inclusive range of the window's property values. */
  TemporalAdjacencyBounds bounds();

  /** Whether the engine attached a temporal adjacency for the current morsel. */
  boolean isAttached();
}
