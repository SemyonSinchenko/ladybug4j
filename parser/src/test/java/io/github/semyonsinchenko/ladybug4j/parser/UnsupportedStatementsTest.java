package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import org.junit.jupiter.api.Test;

class UnsupportedStatementsTest {

  @Test
  void unsupportedStatementsFailWithTheStableDiagnostic() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> UnsupportedStatements.reject(StatementCategory.UNSUPPORTED_STATEMENT));
    assertEquals("LBJ-parser-unsupported-statements", failure.diagnosticId());
    assertEquals("UnsupportedStatements", failure.contract());
  }

  @Test
  void broadGqlFailsWithTheSameStableDiagnosticAndCategoryDetail() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> UnsupportedStatements.reject(StatementCategory.BROAD_GQL));
    assertEquals("LBJ-parser-unsupported-statements", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("BROAD_GQL"));
  }

  @Test
  void supportedStatementsAreARoutingError() {
    assertThrows(
        IllegalStateException.class,
        () -> UnsupportedStatements.reject(StatementCategory.SUPPORTED));
  }
}
