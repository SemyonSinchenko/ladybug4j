package io.github.semyonsinchenko.ladybug4j.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import org.junit.jupiter.api.Test;

class BinderPlaceholdersTest {

  @Test
  void recursivePathFailsWithTheStableDiagnostic() {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> RecursivePath.reject("()*"));
    assertEquals("LBJ-binder-recursive-path", failure.diagnosticId());
    assertEquals("RecursivePath", failure.contract());
  }

  @Test
  void unsupportedBindingFeaturesFailWithTheirStableDiagnostics() {
    Object[][] rows = {
      {(Runnable) () -> UnsupportedExpressions.reject("OR"), "LBJ-binder-unsupported-expressions"},
      {(Runnable) () -> UnsupportedLiterals.reject("1.5"), "LBJ-binder-unsupported-literals"},
      {(Runnable) () -> UnsupportedCasts.reject("CAST"), "LBJ-binder-unsupported-casts"},
      {(Runnable) () -> UnsupportedTypes.reject("TIMESTAMP"), "LBJ-binder-unsupported-types"},
      {(Runnable) () -> UnsupportedPatterns.reject("map"), "LBJ-binder-unsupported-patterns"},
    };
    for (Object[] row : rows) {
      UnsupportedFeatureException failure =
          assertThrows(UnsupportedFeatureException.class, ((Runnable) row[0])::run);
      assertEquals(row[1], failure.diagnosticId());
    }
  }
}
