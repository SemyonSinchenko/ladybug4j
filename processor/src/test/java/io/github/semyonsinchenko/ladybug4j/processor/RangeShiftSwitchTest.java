package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;

/**
 * Proves the change 135.1 conformance switch reached the test JVM: runs only when {@code
 * LADYBUG4J_TEST_RANGE_SHIFT} is set, so a conformance run that shows this test as skipped did not
 * exercise range selections.
 */
class RangeShiftSwitchTest {

  @Test
  void theSwitchShiftsTheNumberSource() {
    assumeTrue(System.getenv("LADYBUG4J_TEST_RANGE_SHIFT") != null, "switch off");
    assertTrue(TestPlans.NumberSource.RANGE_SHIFT > 0, "shift parsed");
  }
}
