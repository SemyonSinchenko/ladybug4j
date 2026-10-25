package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Every committed benchmark query parses into one {@code QUERY} statement whose rendering equals
 * its reviewed golden. Run with {@code -Dladybug4j.updateGoldens=true} to rewrite the goldens, then
 * review the diff.
 */
class BenchmarkAstTest {

  static final Path GOLDENS = Path.of("src/test/resources/golden/benchmark");

  static Path query(int number) {
    return OracleCorpus.repositoryRoot()
        .resolve("benchmark/harness/workload/queries/q%02d.cypher".formatted(number));
  }

  static String render(int number) throws IOException {
    List<Statement> statements = Parser.parseQuery(Files.readString(query(number)));
    assertEquals(1, statements.size());
    assertEquals(StatementType.QUERY, statements.get(0).statementType());
    return AstRenderer.render(statements);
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
                      Path golden = GOLDENS.resolve("q%02d.ast".formatted(number));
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
    String golden = Files.readString(GOLDENS.resolve("q06.ast"));
    String perturbed = golden.replace("\"Nova_Air\"", "\"Nova Air\"");
    assertNotEquals(golden, perturbed, "the perturbation must change the golden");
    assertNotEquals(perturbed, render(6));
  }
}
