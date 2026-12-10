package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * The stable attribution of an explicit byte copy. Every recorded copied byte names exactly one
 * reason; {@link MemoryMetrics} exposes no unattributed copy recording. {@code GROW} attributes the
 * bytes a geometric buffer growth carries to its replacement allocation. {@code RESULT} attributes
 * the rows a sink materializes (a result collector or accumulate appending flattened tuples) and
 * the rows an accumulated-table scan reads back into vectors, and the element values a list
 * function or list lambda copies into its produced value or its lambda's child domain. {@code
 * DECIMAL_WIDENING} attributes the 16-byte {@code decimal128} values an Arrow export writes for a
 * decimal whose execution values are 2, 4 or 8 bytes wide. {@code INTERVAL_NANOS} attributes the
 * 16-byte {@code month_day_nano} values an Arrow export writes for an {@code INTERVAL} value, whose
 * execution form holds microseconds. {@code UUID_BYTES} attributes the 16 big-endian bytes of
 * {@code arrow.uuid} an Arrow export writes for a {@code UUID}, whose execution form is the stored
 * little-endian {@code INT128} with its top bit flipped (change 158).
 *
 * <p>Codes are explicit values, never ordinals.
 */
public enum CopyReason implements StableCode {
  DECODE(1),
  COMPACT(2),
  INTEROP(3),
  SPILL(4),
  GROW(5),
  RESULT(6),
  DECIMAL_WIDENING(7),
  INTERVAL_NANOS(8),
  UUID_BYTES(9);

  private final int stableCode;

  CopyReason(int stableCode) {
    this.stableCode = stableCode;
  }

  @Override
  public int stableCode() {
    return stableCode;
  }

  @Override
  public String stableName() {
    return name();
  }
}
