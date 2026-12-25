package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import org.junit.jupiter.api.Test;

/**
 * Id-hash-join "Probe pass filter decides each tuple once": the partition and sub-partition passes
 * of a plan keep every hash in exactly one pass, and only the first pass decides null keys.
 */
class PassFilterTest {

  private static long hash(int partition, long below) {
    return ((long) partition << HashTable.PARTITION_SHIFT) | below;
  }

  @Test
  void partitionGroupsKeepTheirPartitionsOnly() {
    int mask = 15;
    PassFilter first = new PassFilter(true, new long[] {0b0101}, mask, 0, 0);
    PassFilter second = new PassFilter(false, new long[] {0b1010}, mask, 0, 0);
    assertTrue(first.nullKeys());
    assertFalse(second.nullKeys());
    for (int p = 0; p < 4; p++) {
      long hash = hash(p, 12345);
      assertEquals(p % 2 == 0, first.keeps(hash), "partition " + p);
      assertEquals(p % 2 == 1, second.keeps(hash), "partition " + p);
    }
    assertFalse(first.keeps(hash(4, 0)));
  }

  @Test
  void subPartitionPassesSplitOnePartitionWithoutOverlap() {
    int mask = 255;
    int bits = 3;
    long[] partition200 = new long[4];
    partition200[200 >>> 6] |= 1L << 200;
    PassFilter[] passes = new PassFilter[1 << bits];
    for (int v = 0; v < passes.length; v++) {
      passes[v] = new PassFilter(v == 0, partition200, mask, bits, v);
    }
    java.util.Random random = new java.util.Random(140);
    for (int i = 0; i < 10_000; i++) {
      long hash = hash(200, random.nextLong() & ((1L << HashTable.PARTITION_SHIFT) - 1));
      int kept = 0;
      for (PassFilter pass : passes) {
        if (pass.keeps(hash)) {
          kept++;
        }
      }
      assertEquals(1, kept, "hash " + Long.toHexString(hash));
      assertFalse(passes[0].keeps(hash(201, hash & 0xffff)));
    }
  }
}
