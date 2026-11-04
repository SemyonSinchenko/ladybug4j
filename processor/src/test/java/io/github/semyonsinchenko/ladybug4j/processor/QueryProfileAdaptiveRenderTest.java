package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import org.junit.jupiter.api.Test;

/** The adaptive-only profile fields rendered per region (design D6). */
class QueryProfileAdaptiveRenderTest {

  private static PhysicalPlan plan() {
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 1, 10, SelectionForm.ALL);
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(1, source, new int[] {0}, false, new TestPlans.Events());
    return TestPlans.plan(TestPlans.descriptor(1), source, sink);
  }

  @Test
  void anAdaptiveRegionPrintsItsQueueWaitSwitchCountAndInterpretedBatches() {
    QueryProfile profile = new QueryProfile(2, 1);
    profile.recordRegion(1, "GENERATED", 1_000_000, 200_000, true);
    profile.add(QueryProfile.Metric.SWITCHED_WORKERS, 1, 2);
    profile.add(QueryProfile.Metric.INTERPRETED_BATCHES, 1, 5);
    String report = profile.render(plan());
    assertTrue(
        report.contains("codegen=GENERATED compile=1.000ms queue=0.200ms switched=2 interpreted=5"),
        report);
  }

  @Test
  void aNonAdaptiveRegionPrintsNoAdaptiveFields() {
    QueryProfile profile = new QueryProfile(2, 1);
    profile.recordRegion(1, "GENERATED", 1_000_000);
    String report = profile.render(plan());
    assertTrue(report.contains("codegen=GENERATED compile=1.000ms"), report);
    assertFalse(report.contains("queue="), report);
    assertFalse(report.contains("switched="), report);
    assertFalse(report.contains("interpreted="), report);
  }
}
