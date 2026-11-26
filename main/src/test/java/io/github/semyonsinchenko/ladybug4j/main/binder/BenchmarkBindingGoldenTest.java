package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Every benchmark query binds to its reviewed golden rendering, which pins native unique names (the
 * {@code v0.22.1} expression-ID allocation order is not visible through the C API). Run with {@code
 * -Dladybug4j.updateGoldens=true} to rewrite the goldens, then review the diff against the tag's
 * binder source.
 */
class BenchmarkBindingGoldenTest {

  static final Path GOLDENS = Path.of("src/test/resources/golden/binder/benchmark");

  static String render(int number) throws IOException {
    String query =
        Files.readString(
            BinderFixtures.repositoryRoot()
                .resolve("benchmark/harness/workload/queries/q%02d.cypher".formatted(number)));
    return BoundStatementRenderer.render(
        Binder.bind(
            BinderFixtures.parse(query),
            TestSchemas.benchmark(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator()));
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
                      Path golden = GOLDENS.resolve("q%02d.bound".formatted(number));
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
    String golden = Files.readString(GOLDENS.resolve("q30.bound"));
    String perturbed = golden.replace("_0_c", "_1_c");
    assertNotEquals(golden, perturbed, "the perturbation must change the golden");
    assertNotEquals(perturbed, render(30));
  }
}
