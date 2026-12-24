package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * A mask over a large domain starts as a sorted list of offsets and becomes a bitmap when the list
 * overflows. In both forms every read answers as a reference bit set does: single offsets,
 * ascending positions and runs at word and node-group boundaries, counts, next offsets and range
 * tests, after duplicates, unions of either form, and an overflow in the middle of a union.
 */
class SemiMaskSparseTest {

  /** 2^20 offsets: a 128 KiB bitmap, a 1,024-entry list. */
  private static final long MAX_OFFSET = (1L << 20) - 1;

  @Test
  void smallDomainsStayBitmapsAndLargeOnesStartSparse() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("semi-mask-sparse", ScopeRole.QUERY)) {
      try (SemiMask small =
              SemiMask.create(SemiMask.SPARSE_MIN_WORDS * 64L - 1 - 64, governor, scope);
          SemiMask large = SemiMask.create(MAX_OFFSET, governor, scope)) {
        assertFalse(small.isSparse());
        assertTrue(large.isSparse());
        assertEquals(SemiMask.SPARSE_MAX_ENTRIES * 8L, large.byteSize());
        assertTrue(governor.outstandingBytes() >= small.byteSize() + large.byteSize());
      }
      assertEquals(0, governor.outstandingBytes());
    }
  }

  @Test
  void sparseAndConvertedMasksAnswerAsABitSet() {
    Random random = new Random(95);
    for (int marks : new int[] {0, 1, 7, 500, SemiMask.SPARSE_MAX_ENTRIES, 1500, 5000}) {
      BitSet expected = new BitSet();
      SemiMask mask = TestSemiMasks.create(MAX_OFFSET);
      for (int m = 0; m < marks; m++) {
        long offset = pick(random);
        mask.mask(offset);
        expected.set((int) offset);
        if (m % 5 == 0) {
          mask.mask(offset);
        }
      }
      mask.enable();
      check(mask, expected, random, "marks " + marks);
      mask.close();
    }
  }

  @Test
  void unionsOfEitherFormEqualTheUnionOfTheirBitSets() {
    Random random = new Random(951);
    int[][] sizes = {{3, 4}, {600, 600}, {10, 3000}, {3000, 10}, {2000, 2000}};
    for (int[] size : sizes) {
      BitSet expected = new BitSet();
      SemiMask a = TestSemiMasks.create(MAX_OFFSET);
      SemiMask b = TestSemiMasks.create(MAX_OFFSET);
      fill(a, expected, size[0], random);
      fill(b, expected, size[1], random);
      SemiMask merged = TestSemiMasks.create(MAX_OFFSET);
      merged.union(a);
      merged.union(b);
      merged.enable();
      String where = Arrays.toString(size);
      check(merged, expected, random, where);
      a.union(b);
      a.enable();
      check(a, expected, random, where + " in place");
      merged.close();
      a.close();
      b.close();
    }
  }

  private static void fill(SemiMask mask, BitSet expected, int marks, Random random) {
    for (int m = 0; m < marks; m++) {
      long offset = pick(random);
      mask.mask(offset);
      expected.set((int) offset);
    }
  }

  /** Offsets clustered at word and node-group edges, and anywhere. */
  private static long pick(Random random) {
    return switch (random.nextInt(4)) {
      case 0 -> random.nextInt(1 << 20);
      case 1 -> (random.nextInt(16) << 16) + random.nextInt(3) - 1 & (int) MAX_OFFSET;
      case 2 -> (random.nextInt(1 << 14) << 6) + 63;
      default -> random.nextInt(4096);
    };
  }

  private static void check(SemiMask mask, BitSet expected, Random random, String where) {
    assertEquals(expected.cardinality(), mask.getNumMaskedNodes(), where);
    for (int i = 0; i < 2000; i++) {
      long offset = pick(random);
      assertEquals(expected.get((int) offset), mask.isMasked(offset), where + " at " + offset);
    }
    assertFalse(mask.isMasked(MAX_OFFSET + 5), where);
    for (int i = 0; i < 300; i++) {
      long start = pick(random);
      long end = Math.min(start + random.nextInt(9000), MAX_OFFSET + 100);
      int fromBit = (int) start;
      int toBit = (int) Math.min(end, MAX_OFFSET + 1);
      long count = expected.get(fromBit, Math.max(fromBit, toBit)).cardinality();
      assertEquals(count, mask.countMasked(start, end), where + " count " + start);
      int next = expected.nextSetBit(fromBit);
      long expectedNext = next >= 0 && next < toBit ? next : -1;
      assertEquals(expectedNext, mask.nextMasked(start, end), where + " next " + start);
      assertEquals(expectedNext >= 0, mask.anyMasked(start, end), where + " any " + start);
      // A run of positions from a base, and the same positions one by one with gaps.
      long base = Math.max(0, start - 100);
      int first = (int) (start - base);
      int length = (int) Math.min(2048, Math.max(0, end - start));
      int[] run = new int[length];
      int kept = mask.retainMaskedRun(run, first, length, base);
      int[] runExpected = expectedRun(expected, base, first, length);
      assertArrayEquals(runExpected, Arrays.copyOf(run, kept), where + " run " + start);
      int[] positions = new int[length];
      int count2 = 0;
      for (int p = first; p < first + length; p += 1 + random.nextInt(3)) {
        positions[count2++] = p;
      }
      int[] gapsExpected = new int[count2];
      int expectedKept = 0;
      for (int p = 0; p < count2; p++) {
        long offset = base + positions[p];
        if (offset <= MAX_OFFSET && expected.get((int) offset)) {
          gapsExpected[expectedKept++] = positions[p];
        }
      }
      int keptGaps = mask.retainMasked(positions, count2, base);
      assertArrayEquals(
          Arrays.copyOf(gapsExpected, expectedKept),
          Arrays.copyOf(positions, keptGaps),
          where + " positions " + start);
    }
  }

  private static int[] expectedRun(BitSet expected, long base, int first, int length) {
    int[] out = new int[length];
    int kept = 0;
    for (int p = first; p < first + length; p++) {
      long offset = base + p;
      if (offset <= MAX_OFFSET && expected.get((int) offset)) {
        out[kept++] = p;
      }
    }
    return Arrays.copyOf(out, kept);
  }
}
