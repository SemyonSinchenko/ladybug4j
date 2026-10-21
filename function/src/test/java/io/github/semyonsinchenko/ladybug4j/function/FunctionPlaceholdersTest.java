package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import org.junit.jupiter.api.Test;

class FunctionPlaceholdersTest {

  @Test
  void extensionFunctionsFailWithTheStableDiagnostic() {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> ExtensionFunctions.reject("HNSW"));
    assertEquals("LBJ-function-extension-functions", failure.diagnosticId());
    assertEquals("ExtensionFunctions", failure.contract());
    assertTrue(failure.getMessage().contains("HNSW"));
  }

  @Test
  void arbitraryUserFunctionsFailWithTheStableDiagnostic() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class, () -> ArbitraryUserFunctions.reject("my_udf"));
    assertEquals("LBJ-function-arbitrary-user-functions", failure.diagnosticId());
    assertEquals("ArbitraryUserFunctions", failure.contract());
    assertTrue(failure.getMessage().contains("my_udf"));
  }

  @Test
  void codePointCaseAndCollationOperationsFailWithStableDiagnostic() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () ->
                io.github.semyonsinchenko.ladybug4j.function.string.UnsupportedStringOperations
                    .reject("LOWER"));
    assertEquals("LBJ-function-unsupported-string-operations", failure.diagnosticId());
    assertEquals("UnsupportedStringOperations", failure.contract());
    assertTrue(failure.getMessage().contains("LOWER"));
  }
}
