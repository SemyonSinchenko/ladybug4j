package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The morsel boundary hook with its gate off, as every worker runs when no recording enables the
 * morsel events: a claim and an exhaust allocate nothing.
 */
class MorselTrackerAllocationTest {

  @Tag("allocation")
  @Test
  @Timeout(120)
  void disabledTrackerAllocatesNothingPerClaimOrExhaust() {
    OperatorProfile profile = new OperatorProfile(2);
    MorselTracker tracker = new MorselTracker(false, false, 7, 0, 0, List.of(), profile);
    ScanMetrics metrics = new ScanMetrics();
    long[] range = {0};
    long claim =
        AllocationBudget.bytesPerIteration(
            () -> {
              long start = range[0];
              tracker.morselClaimed(0, start, start + 2048, metrics);
              range[0] = start + 2048;
            });
    long exhaust = AllocationBudget.bytesPerIteration(tracker::sourceExhausted);
    long cycle =
        AllocationBudget.bytesPerIteration(
            () -> {
              tracker.morselClaimed(0, 0, 1, null);
              tracker.sourceExhausted();
            });
    assertEquals(0, claim, "bytes per claim with the gate off");
    assertEquals(0, exhaust, "bytes per exhaust with the gate off");
    assertEquals(0, cycle, "bytes per claim and exhaust with the gate off");
  }
}
