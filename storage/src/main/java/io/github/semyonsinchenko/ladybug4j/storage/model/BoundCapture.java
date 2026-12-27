package io.github.semyonsinchenko.ladybug4j.storage.model;

import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;

/**
 * How {@link RelTableScan#init(io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector,
 * BoundCapture)} treats bound positions it cannot serve.
 */
public enum BoundCapture {
  /** Every selected bound ID must be non-null and of the direction's bound table. */
  STRICT,
  /**
   * Null bound IDs and IDs of other node tables are skipped: an extend capturing a whole bound
   * batch serves only its own table's nodes, as native does per bound node.
   */
  MATCHING_NON_NULL
}
