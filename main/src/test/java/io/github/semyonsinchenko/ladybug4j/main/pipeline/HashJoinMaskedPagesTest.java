package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.SemiMasker;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Masked node scans of the native benchmark fixture database (task 4.4): a scan whose semi mask
 * sets no offset skips its node groups, emits nothing, and reads no page of the file.
 */
class HashJoinMaskedPagesTest {

  private static PipelineFixture fixture;

  @BeforeAll
  static void open() {
    fixture = NativeFixtures.benchmarkPipeline();
  }

  @AfterAll
  static void close() {
    fixture.close();
  }

  private static List<PhysicalOperator> operators(PhysicalPlan plan, PhysicalOperatorType type) {
    List<PhysicalOperator> found = new ArrayList<>();
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id).type() == type) {
        found.add(plan.operator(id));
      }
    }
    return found;
  }

  @Test
  void maskedScansReadNoPageOfASkippedGroupAndAnEmptyMaskEmitsNothing() {
    PhysicalPlan plan =
        fixture.map(
            "MATCH (p:Person)-[:personIsLocatedIn]->(pl:Place) WHERE pl.name = 'NoSuchPlace' "
                + "AND p.ID > 0 RETURN p.ID, pl.name");
    SemiMasker masker = (SemiMasker) operators(plan, PhysicalOperatorType.SEMI_MASKER).getFirst();
    int scan = masker.targetIds().getFirst();
    for (int threads : new int[] {1, 4}) {
      PipelineFixture.Run run = fixture.executeInAllModes(plan, threads);
      assertEquals(List.of(), run.rows());
      QueryProfile profile = run.profile();
      assertEquals(0, profile.get(QueryProfile.Metric.MASK_SET_OFFSETS, masker.id()));
      assertEquals(0, profile.get(QueryProfile.Metric.OUTPUT_ROWS, scan), "nothing emitted");
      assertEquals(0, profile.get(QueryProfile.Metric.PAGES_READ, scan), "no page read");
      assertTrue(profile.get(QueryProfile.Metric.MASK_GROUPS_SKIPPED, scan) > 0);
    }
  }
}
