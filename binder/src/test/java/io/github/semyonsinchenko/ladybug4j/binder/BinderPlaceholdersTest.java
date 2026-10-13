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
}
