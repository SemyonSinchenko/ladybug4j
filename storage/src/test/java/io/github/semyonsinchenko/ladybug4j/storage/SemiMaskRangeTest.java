package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Random;
import org.junit.jupiter.api.Test;

/** The allocation-free range test agrees with a per-offset scan over every range and word edge. */
class SemiMaskRangeTest {

  @Test
  void anyMaskedMatchesAPerOffsetScan() {
    Random random = new Random(160_016L);
    int maxOffset = 199;
    for (int round = 0; round < 20; round++) {
      SemiMask mask = SemiMask.create(maxOffset);
      int bits = round % 5 == 0 ? 0 : 1 + random.nextInt(4);
      for (int i = 0; i < bits; i++) {
        mask.mask(random.nextInt(maxOffset + 1));
      }
      mask.enable();
      for (int start = -2; start <= maxOffset + 2; start++) {
        for (int end = start; end <= maxOffset + 3; end++) {
          boolean expected = false;
          for (int offset = Math.max(0, start); offset < Math.min(end, maxOffset + 1); offset++) {
            expected |= mask.isMasked(offset);
          }
          assertEquals(expected, mask.anyMasked(start, end), "[" + start + ", " + end + ")");
        }
      }
    }
  }
}
