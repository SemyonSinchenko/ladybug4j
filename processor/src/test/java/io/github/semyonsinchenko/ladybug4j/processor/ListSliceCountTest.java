package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.processor.scan.NodeScanMorsels;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import org.junit.jupiter.api.Test;

/** Which ranges are heavy and how many slices a long list is cut into. */
class ListSliceCountTest {

  private static final long ROWS = NodeScanMorsels.LIST_SLICE_ROWS;
  private static final long MIN = NodeScanMorsels.LIST_SPLIT_MIN_ROWS;

  @Test
  void aListGetsOneSlicePerSliceRowsBegunUpToTheWorkers() {
    assertEquals(1, RelTableScan.listSlices(0, 8, ROWS));
    assertEquals(1, RelTableScan.listSlices(ROWS, 8, ROWS));
    assertEquals(2, RelTableScan.listSlices(ROWS + 1, 8, ROWS));
    assertEquals(4, RelTableScan.listSlices(25_555, 8, ROWS));
    assertEquals(2, RelTableScan.listSlices(25_555, 2, ROWS));
    assertEquals(8, RelTableScan.listSlices(250_000, 8, ROWS));
  }

  @Test
  void aRangeIsHeavyAboveTheMinimumAndAWorkersShare() {
    assertTrue(NodeScanMorsels.heavy(MIN, 4 * MIN, 8));
    assertFalse(NodeScanMorsels.heavy(MIN - 1, MIN, 8));
    assertFalse(NodeScanMorsels.heavy(MIN, 8 * MIN, 8));
  }
}
