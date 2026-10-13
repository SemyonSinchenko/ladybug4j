package io.github.semyonsinchenko.ladybug4j.common.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class TypeDescriptorTest {

  @Test
  void identityUsesExplicitCodeAndName() {
    TypeDescriptor descriptor = new TypeDescriptor(64, "INT64");
    assertEquals(64, descriptor.stableCode());
    assertEquals("INT64", descriptor.stableName());
  }

  @Test
  void rejectsInvalidStableIdentity() {
    assertThrows(IllegalArgumentException.class, () -> new TypeDescriptor(-1, "INT64"));
    assertThrows(IllegalArgumentException.class, () -> new TypeDescriptor(64, "int64"));
    assertThrows(NullPointerException.class, () -> new TypeDescriptor(64, null));
  }
}
