package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.processor.aggregate.HashAggregateScan;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import org.junit.jupiter.api.Test;

/**
 * Hash-aggregate "Partitions larger than the room merge in passes": the levels of sub-partition
 * passes add 4 hash bits each from bit 51 down, never reach the directory's bits below 22, and stop
 * after at most 7 levels.
 */
class AggregatePassLevelsTest {

  @Test
  void levelsStopBeforeTheDirectoryBits() {
    for (int first = 1; first <= HashAggregateScan.PASS_BITS; first++) {
      int levels = 1;
      int bits = first;
      while (HashAggregateScan.deeperBits(bits) > 0) {
        bits = HashAggregateScan.deeperBits(bits);
        levels++;
      }
      assertTrue(bits <= HashAggregateScan.MAX_PASS_BITS, "bits " + bits);
      assertTrue(HashTable.PARTITION_SHIFT - bits >= 22, "lowest bit " + (52 - bits));
      assertTrue(levels <= 8, "levels " + levels);
      assertEquals(-1, HashAggregateScan.deeperBits(bits));
    }
    assertEquals(7, levelsFrom(HashAggregateScan.PASS_BITS));
  }

  private static int levelsFrom(int first) {
    int levels = 1;
    for (int bits = first; HashAggregateScan.deeperBits(bits) > 0; ) {
      bits = HashAggregateScan.deeperBits(bits);
      levels++;
    }
    return levels;
  }
}
