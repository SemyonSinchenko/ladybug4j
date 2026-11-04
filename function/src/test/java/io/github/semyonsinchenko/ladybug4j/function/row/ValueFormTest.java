package io.github.semyonsinchenko.ladybug4j.function.row;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import org.junit.jupiter.api.Test;

/** The one row-storage mapping: every layout form, every fixed width, and the two rejections. */
class ValueFormTest {

  @Test
  void everyFixedWidthMapsToItsForm() {
    assertEquals(ValueForm.FIXED_1, ValueForm.of(VectorLayout.fixedWidth(1, false)));
    assertEquals(ValueForm.FIXED_2, ValueForm.of(VectorLayout.fixedWidth(2, true)));
    assertEquals(ValueForm.FIXED_4, ValueForm.of(VectorLayout.fixedWidth(4, false)));
    assertEquals(ValueForm.FIXED_8, ValueForm.of(VectorLayout.fixedWidth(8, true)));
    assertEquals(ValueForm.FIXED_16, ValueForm.of(VectorLayout.fixedWidth(16, false)));
  }

  @Test
  void everyOtherLayoutFormMaps() {
    assertEquals(ValueForm.BOOLEAN, ValueForm.of(VectorLayout.booleanLayout(false)));
    assertEquals(ValueForm.UTF8, ValueForm.of(VectorLayout.utf8(true)));
    assertEquals(ValueForm.INTERNAL_ID, ValueForm.of(VectorLayout.internalId(true)));
  }

  @Test
  void anUnsupportedFixedWidthFailsNamingTheWidth() {
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class, () -> ValueForm.of(VectorLayout.fixedWidth(12, false)));
    assertEquals("unsupported fixed width 12", failure.getMessage());
  }

  @Test
  void anUnsupportedLayoutFailsNamingItsKind() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ValueForm.of(VectorLayout.forPhysicalType(PhysicalTypeId.INTERVAL)));
  }

  @Test
  void byteWidthsMatchTheRowGeometry() {
    assertEquals(1, ValueForm.FIXED_1.byteWidth());
    assertEquals(2, ValueForm.FIXED_2.byteWidth());
    assertEquals(4, ValueForm.FIXED_4.byteWidth());
    assertEquals(8, ValueForm.FIXED_8.byteWidth());
    assertEquals(16, ValueForm.FIXED_16.byteWidth());
    assertEquals(1, ValueForm.BOOLEAN.byteWidth());
    assertEquals(0, ValueForm.UTF8.byteWidth());
    assertEquals(8, ValueForm.INTERNAL_ID.byteWidth());
  }
}
