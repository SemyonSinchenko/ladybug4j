package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;

/**
 * Which probe tuples one pass of a spilled hash join decides: those whose key hash falls into the
 * pass's partitions and, for a sub-partition pass, whose hash bits {@code [shift, shift + bits)}
 * equal the pass's value; and probe tuples with a null key in the first pass only.
 *
 * <p>Lifetime: immutable, one per pass; read by the probe's workers.
 */
public final class PassFilter {

  private final boolean nullKeys;
  private final long[] partitions;
  private final int partitionMask;
  private final int shift;
  private final long subMask;
  private final long subValue;

  /**
   * @param partitions the partitions of the pass, as a bit set over partition indexes
   * @param partitionMask the table's partition mask over hash bits 52 and up
   * @param subBits the hash bits below bit 52 that select a sub-partition, 0 for none
   * @param subValue the sub-partition's value of those bits
   */
  public PassFilter(
      boolean nullKeys, long[] partitions, int partitionMask, int subBits, long subValue) {
    this.nullKeys = nullKeys;
    this.partitions = partitions.clone();
    this.partitionMask = partitionMask;
    this.shift = HashTable.PARTITION_SHIFT - subBits;
    this.subMask = (1L << subBits) - 1;
    this.subValue = subValue;
  }

  /** Whether the pass decides probe tuples with a null key. */
  public boolean nullKeys() {
    return nullKeys;
  }

  /** Whether the pass decides a probe tuple whose combined key hash is {@code hash}. */
  public boolean keeps(long hash) {
    int partition = (int) (hash >>> HashTable.PARTITION_SHIFT) & partitionMask;
    return (partitions[partition >>> 6] & (1L << partition)) != 0
        && ((hash >>> shift) & subMask) == subValue;
  }
}
