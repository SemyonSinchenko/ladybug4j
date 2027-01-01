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

  private static final Path EXACT =
      Path.of(
          "src/testFixtures/java/io/github/semyonsinchenko/ladybug4j/processor/testing/"
              + "ExactReference.java");

  private static final Path INTERVAL =
      Path.of(
          "src/testFixtures/java/io/github/semyonsinchenko/ladybug4j/processor/testing/"
              + "IntervalReference.java");

  private static final Path LISTS =
      Path.of(
          "src/testFixtures/java/io/github/semyonsinchenko/ladybug4j/processor/testing/"
              + "ListReference.java");

  private static final Path TEMPORAL =
      Path.of(
          "src/testFixtures/java/io/github/semyonsinchenko/ladybug4j/processor/testing/"
              + "TemporalReference.java");

  @Test
  void theRowOracleImportsNothingFromTheExpressionModule() throws Exception {
    List<String> imports =
        Files.readAllLines(SOURCE).stream().filter(line -> line.startsWith("import ")).toList();
    assertFalse(imports.isEmpty());
    for (String line : imports) {
      assertFalse(line.contains("ladybug4j.expression"), line);
      assertFalse(line.contains("ladybug4j.function.hash"), line);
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

  /** The exact numeric oracle computes with BigInteger and BigDecimal only. */
  @Test
  void theExactNumericOracleSharesNoDefinition() throws Exception {
    for (Path file : List.of(SOURCE, EXACT)) {
      String source = Files.readString(file);
      for (String forbidden :
          List.of(
              "Int128Definitions",
              "DecimalDefinitions",
              "Int128Math",
              "ladybug4j.function.kernel.CastDefinitions",
              "ladybug4j.expression",
              "ladybug4j.codegen")) {
        assertFalse(source.contains(forbidden), file.getFileName() + " uses " + forbidden);
      }
    }
  }

  /**
   * The temporal oracle converts with BigInteger, explicit truncation and floor, and its own range
   * checks: no timestamp definition, timestamp text conversion or cast definition.
   */
  @Test
  void theTemporalOracleSharesNoDefinition() throws Exception {
    for (Path file : List.of(SOURCE, TEMPORAL)) {
      String source = Files.readString(file);
      for (String forbidden :
          List.of(
              "TimestampDefinitions",
              "TimestampScalars",
              "TimestampText",
              "DateParser",
              "CastDefinitions",
              "ladybug4j.expression",
              "ladybug4j.codegen")) {
        assertFalse(source.contains(forbidden), file.getFileName() + " uses " + forbidden);
      }
    }
    assertTrue(Files.readString(TEMPORAL).contains("BigInteger"));
  }

  private static final Path TEXT =
      Path.of(
          "src/testFixtures/java/io/github/semyonsinchenko/ladybug4j/processor/testing/"
              + "TextReference.java");

  /**
   * The text cast oracle parses with regular expressions, BigInteger, BigDecimal and the JDK
   * floating parsers, and renders with BigDecimal and java.time: no text cast definition, number
   * parser or writer, or date or timestamp text of the engine.
   */
  @Test
  void theTextCastOracleSharesNoDefinition() throws Exception {
    for (Path file : List.of(SOURCE, TEXT)) {
      String source = Files.readString(file);
      for (String forbidden :
          List.of(
              "TextCastDefinitions",
              "TextToNumber",
              "ValueText",
              "FloatingText.writeFixed",
              "Int128Math",
              "DecimalText",
              "TimestampText",
              "DateParser",
              "ladybug4j.expression",
              "ladybug4j.codegen")) {
        assertFalse(source.contains(forbidden), file.getFileName() + " uses " + forbidden);
      }
    }
    String source = Files.readString(TEXT);
    assertTrue(source.contains("BigDecimal") && source.contains("LocalDate"));
  }

  /**
   * The interval oracle computes with BigInteger and LocalDate: no interval kernel, math helper or
   * interval element kernel, on any file of the oracle.
   */
  @Test
  void theIntervalOracleSharesNoDefinition() throws Exception {
    for (Path file : List.of(SOURCE, INTERVAL, LISTS)) {
      String source = Files.readString(file);
      for (String forbidden :
          List.of(
              "IntervalDefinitions",
              "IntervalMath",
              "positionInterval",
              "containsInterval",
              "mapExtractInterval",
              "ladybug4j.expression",
              "ladybug4j.codegen")) {
        assertFalse(source.contains(forbidden), file.getFileName() + " uses " + forbidden);
      }
    }
    String source = Files.readString(INTERVAL);
    assertTrue(source.contains("BigInteger") && source.contains("LocalDate"));
  }
}
