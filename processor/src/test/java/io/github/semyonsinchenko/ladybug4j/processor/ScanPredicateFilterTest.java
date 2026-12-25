package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanPredicateFilter;
import org.junit.jupiter.api.Test;

/** The selectivity rule of scan predicates. */
class ScanPredicateFilterTest {

  @Test
  void selectivePredicatesApplyToEveryBatch() {
    for (long batch = 1; batch <= 40; batch++) {
      assertTrue(ScanPredicateFilter.applies(0, 0, batch), "no sample yet");
      assertTrue(ScanPredicateFilter.applies(10_000, 5_000, batch), "half kept");
    }
  }

  @Test
  void predicatesThatKeepMostRowsSampleEverySixteenthBatch() {
    int applied = 0;
    for (long batch = 1; batch <= 64; batch++) {
      if (ScanPredicateFilter.applies(10_000, 9_000, batch)) {
        applied++;
        assertEquals(0, batch % ScanPredicateFilter.SAMPLE_INTERVAL);
      }
    }
    assertEquals(64 / ScanPredicateFilter.SAMPLE_INTERVAL, applied);
    assertFalse(ScanPredicateFilter.applies(10_000, 5_001, 1));
  }
}
