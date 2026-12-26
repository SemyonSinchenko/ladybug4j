package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Every benchmark query plans to its reviewed golden: the native join encoding followed by the
 * explain text. Run with {@code -Dladybug4j.updateGoldens=true} to rewrite the goldens, then review
 * the diff against the native planner shapes recorded in the design.
 */
class BenchmarkPlanGoldenTest {

  static final Path GOLDENS = Path.of("src/test/resources/golden/planner/benchmark");

  static String render(int number) {
    LogicalPlan plan = PlannerFixtures.benchmark(number);
    return "encodeJoin " + plan.encodeJoin() + "\n" + plan.explain();
  }

  @TestFactory
  Stream<DynamicTest> everyBenchmarkQueryMatchesItsGolden() {
    boolean update = Boolean.getBoolean("ladybug4j.updateGoldens");
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            number ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(number),
                    () -> {
                      Path golden = GOLDENS.resolve("q%02d.logical".formatted(number));
                      String rendering = render(number);
                      if (update) {
                        Files.createDirectories(GOLDENS);
                        Files.writeString(golden, rendering);
                      }
                      assertTrue(Files.isRegularFile(golden), "missing golden " + golden);
                      assertEquals(Files.readString(golden), rendering);
                    }));
  }

  @Test
  void aPerturbedGoldenIsDetected() throws IOException {
    String golden = Files.readString(GOLDENS.resolve("q30.logical"));
    String perturbed = golden.replace("HASH_JOIN[c._ID,creator._ID]", "HASH_JOIN[c._ID]");
    assertNotEquals(golden, perturbed, "the perturbation must change the golden");
    assertNotEquals(perturbed, render(30));
  }
}
