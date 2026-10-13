package io.github.semyonsinchenko.ladybug4j.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import org.junit.jupiter.api.Test;

class CatalogPlaceholdersTest {

  @Test
  void nestedTypesFailWithTheStableDiagnostic() {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> NestedTypes.reject("STRUCT"));
    assertEquals("LBJ-catalog-nested-types", failure.diagnosticId());
    assertEquals("NestedTypes", failure.contract());
    assertTrue(failure.getMessage().contains("STRUCT"));
  }

  @Test
  void extensionTypesFailWithTheStableDiagnostic() {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> ExtensionTypes.reject("HNSW"));
    assertEquals("LBJ-catalog-extension-types", failure.diagnosticId());
    assertEquals("ExtensionTypes", failure.contract());
    assertTrue(failure.getMessage().contains("HNSW"));
  }
}
