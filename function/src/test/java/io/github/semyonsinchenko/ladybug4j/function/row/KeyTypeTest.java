package io.github.semyonsinchenko.ladybug4j.function.row;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The one key-type admission: the 15 admitted physical types, the 9 rejected, and the mapping. */
class KeyTypeTest {

  @Test
  void everyAdmittedPhysicalTypeMapsToItsForm() {
    assertEquals(ValueForm.BOOLEAN, KeyType.of(PhysicalTypeId.BOOL).form());
    assertEquals(ValueForm.FIXED_1, KeyType.of(PhysicalTypeId.INT8).form());
    assertEquals(ValueForm.FIXED_2, KeyType.of(PhysicalTypeId.INT16).form());
    assertEquals(ValueForm.FIXED_4, KeyType.of(PhysicalTypeId.INT32).form());
    assertEquals(ValueForm.FIXED_8, KeyType.of(PhysicalTypeId.INT64).form());
    assertEquals(ValueForm.FIXED_1, KeyType.of(PhysicalTypeId.UINT8).form());
    assertEquals(ValueForm.FIXED_2, KeyType.of(PhysicalTypeId.UINT16).form());
    assertEquals(ValueForm.FIXED_4, KeyType.of(PhysicalTypeId.UINT32).form());
    assertEquals(ValueForm.FIXED_8, KeyType.of(PhysicalTypeId.UINT64).form());
    assertEquals(ValueForm.FIXED_16, KeyType.of(PhysicalTypeId.INTERVAL).form());
    assertEquals(KeyType.INTERVAL, KeyType.of(PhysicalTypeId.INTERVAL));
    assertEquals(ValueForm.FIXED_4, KeyType.of(PhysicalTypeId.FLOAT).form());
    assertEquals(ValueForm.FIXED_8, KeyType.of(PhysicalTypeId.DOUBLE).form());
    assertEquals(ValueForm.UTF8, KeyType.of(PhysicalTypeId.STRING).form());
    assertEquals(ValueForm.INTERNAL_ID, KeyType.of(PhysicalTypeId.INTERNAL_ID).form());
  }

  @Test
  void everyOtherPhysicalTypeHasNoKeyType() {
    for (PhysicalTypeId type :
        new PhysicalTypeId[] {
          PhysicalTypeId.ANY,
          PhysicalTypeId.ALP_EXCEPTION_FLOAT,
          PhysicalTypeId.ALP_EXCEPTION_DOUBLE,
          PhysicalTypeId.LIST,
          PhysicalTypeId.ARRAY,
          PhysicalTypeId.STRUCT,
          PhysicalTypeId.POINTER
        }) {
      assertNull(KeyType.ofOrNull(type), type.name());
      IllegalArgumentException failure =
          assertThrows(IllegalArgumentException.class, () -> KeyType.of(type), type.name());
      assertTrue(failure.getMessage().contains(type.name()), failure.getMessage());
    }
  }

  @Test
  void theTwoSetsCoverEveryPhysicalType() {
    int admitted = 0;
    int rejected = 0;
    for (PhysicalTypeId type : PhysicalTypeId.values()) {
      KeyType key = KeyType.ofOrNull(type);
      if (key == null) {
        rejected++;
      } else {
        admitted++;
        // Physical JSON keys as a STRING (change 158).
        assertEquals(
            type == PhysicalTypeId.JSON ? PhysicalTypeId.STRING : type, key.physicalType());
      }
    }
    // Change 123 admits INT128 and UINT128, change 144 INTERVAL, change 158 JSON.
    assertEquals(17, admitted);
    assertEquals(7, rejected);
    assertEquals(PhysicalTypeId.values().length, admitted + rejected);
    assertEquals(EnumSet.allOf(PhysicalTypeId.class).size(), admitted + rejected);
  }

  /**
   * The vector kernels take a {@link KeyType} or an admitted {@link KeyShape}, never a {@code
   * PhysicalTypeId}: {@code VectorHashFunctions.computeHash}/{@code combineHash} and {@code
   * VectorKeyEquality.equalsAt} cannot be called with a type that {@link #ofOrNull} or {@link
   * KeyShape#ofOrNull} rejects, so their accepted set is fixed by construction and there is no
   * second admission switch to drift from it.
   */
  @Test
  void theVectorKernelsAdmitExactlyTheKeyTypes() throws NoSuchMethodException {
    for (java.lang.reflect.Method method :
        io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions.class.getMethods()) {
      if (method.getName().equals("computeHash") || method.getName().equals("combineHash")) {
        Class<?> first = method.getParameterTypes()[0];
        assertTrue(first == KeyType.class || first == KeyShape.class, method.toString());
      }
    }
    for (java.lang.reflect.Method method :
        io.github.semyonsinchenko.ladybug4j.function.hash.VectorKeyEquality.class.getMethods()) {
      if (method.getName().equals("equalsAt")) {
        Class<?> first = method.getParameterTypes()[0];
        assertTrue(first == KeyType.class || first == KeyShape.class, method.toString());
      }
    }
  }

  @Test
  void everyKeyTypeRoundTripsThroughItsPhysicalType() {
    Set<PhysicalTypeId> seen = EnumSet.noneOf(PhysicalTypeId.class);
    for (KeyType key : KeyType.values()) {
      PhysicalTypeId type = key.physicalType();
      assertTrue(seen.add(type), "duplicate physical type " + type);
      assertNotNull(KeyType.ofOrNull(type));
      assertEquals(key, KeyType.of(type));
    }
    assertEquals(KeyType.values().length, seen.size());
  }
}
