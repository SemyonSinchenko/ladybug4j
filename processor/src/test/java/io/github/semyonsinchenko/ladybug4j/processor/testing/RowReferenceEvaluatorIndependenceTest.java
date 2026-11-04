package io.github.semyonsinchenko.ladybug4j.processor.testing;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The row oracle must not share code with the vector evaluators it checks: its source imports
 * nothing from the {@code expression} module and calls no vector kernel.
 */
class RowReferenceEvaluatorIndependenceTest {

  private static final Path SOURCE =
      Path.of(
          "src/testFixtures/java/io/github/semyonsinchenko/ladybug4j/processor/testing/"
              + "RowReferenceEvaluator.java");

  @Test
  void theRowOracleImportsNothingFromTheExpressionModule() throws Exception {
    List<String> imports =
        Files.readAllLines(SOURCE).stream().filter(line -> line.startsWith("import ")).toList();
    assertFalse(imports.isEmpty());
    for (String line : imports) {
      assertFalse(line.contains("ladybug4j.expression"), line);
      assertFalse(line.contains("ladybug4j.function.hash"), line);
      assertFalse(line.contains("StringMorselKernels"), line);
      assertFalse(line.contains("ladybug4j.common.vector"), line);
    }
    String source = Files.readString(SOURCE);
    assertFalse(source.contains("ladybug4j.expression."), "fully qualified expression reference");
    assertFalse(source.contains("GeneratedKernels"), "generated interpreter kernel reference");
    assertFalse(source.contains("KernelEmitter"), "kernel emitter reference");
    assertFalse(source.contains("KernelBodies"), "extracted body reference");
    assertFalse(source.contains("ladybug4j.codegen"), "code generation reference");
    assertFalse(source.contains("ComparisonKernels"), "hand-written kernel reference");
    assertTrue(source.contains("import io.github.semyonsinchenko.ladybug4j.function.scalar"));
    assertTrue(source.contains("import io.github.semyonsinchenko.ladybug4j.function.kernel"));
  }
}
