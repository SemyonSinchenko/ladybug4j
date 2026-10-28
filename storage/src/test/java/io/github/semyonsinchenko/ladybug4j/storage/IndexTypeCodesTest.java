package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import org.junit.jupiter.api.Test;

/** The native index type codes decode to their enums, and unknown codes are format errors. */
class IndexTypeCodesTest {

  @Test
  void constraintTypeCodes() {
    for (IndexConstraintType type : IndexConstraintType.values()) {
      assertEquals(type, IndexConstraintType.fromNativeCode(type.nativeCode()));
    }
    assertEquals(IndexConstraintType.PRIMARY, IndexConstraintType.fromNativeCode(0));
    assertEquals(IndexConstraintType.SECONDARY_NON_UNIQUE, IndexConstraintType.fromNativeCode(1));
    FormatException failure =
        assertThrows(FormatException.class, () -> IndexConstraintType.fromNativeCode(2));
    assertEquals("unknown index constraint type code 2", failure.getMessage());
  }

  @Test
  void definitionTypeCodes() {
    for (IndexDefinitionType type : IndexDefinitionType.values()) {
      assertEquals(type, IndexDefinitionType.fromNativeCode(type.nativeCode()));
    }
    assertEquals(IndexDefinitionType.BUILTIN, IndexDefinitionType.fromNativeCode(0));
    assertEquals(IndexDefinitionType.EXTENSION, IndexDefinitionType.fromNativeCode(1));
    FormatException failure =
        assertThrows(FormatException.class, () -> IndexDefinitionType.fromNativeCode(2));
    assertEquals("unknown index definition type code 2", failure.getMessage());
  }
}
