package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexConstraintType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexDefinitionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexType;
import org.junit.jupiter.api.Test;

/** The native index codes and type names resolve to the contract rows; unknown codes fail. */
class IndexCodesTest {

  @Test
  void constraintTypeCodes() {
    for (IndexConstraintType type : IndexConstraintType.values()) {
      assertEquals(type, IndexCodes.constraintType(type.nativeCode()));
    }
    assertEquals(IndexConstraintType.PRIMARY, IndexCodes.constraintType(0));
    assertEquals(IndexConstraintType.SECONDARY_NON_UNIQUE, IndexCodes.constraintType(1));
    FormatException failure =
        assertThrows(FormatException.class, () -> IndexCodes.constraintType(2));
    assertEquals("unknown index constraint type code 2", failure.getMessage());
  }

  @Test
  void definitionTypeCodes() {
    for (IndexDefinitionType type : IndexDefinitionType.values()) {
      assertEquals(type, IndexCodes.definitionType(type.nativeCode()));
    }
    assertEquals(IndexDefinitionType.BUILTIN, IndexCodes.definitionType(0));
    assertEquals(IndexDefinitionType.EXTENSION, IndexCodes.definitionType(1));
    FormatException failure =
        assertThrows(FormatException.class, () -> IndexCodes.definitionType(2));
    assertEquals("unknown index definition type code 2", failure.getMessage());
  }

  @Test
  void builtinTypeNames() {
    assertEquals(IndexType.HASH, IndexCodes.indexType("HASH"));
    assertEquals(IndexType.ART, IndexCodes.indexType("ART"));
    assertNull(IndexCodes.indexType("hash"));
    assertNull(IndexCodes.indexType("HNSW"));
    assertNull(IndexCodes.indexType(""));
  }
}
