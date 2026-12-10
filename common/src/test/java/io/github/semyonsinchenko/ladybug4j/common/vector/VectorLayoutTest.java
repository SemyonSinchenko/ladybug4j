package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import org.junit.jupiter.api.Test;

/** Physical-layout metadata: identities, exact sizing, and rejection before any reservation. */
class VectorLayoutTest {

  @Test
  void defaultCapacityIsPinned() {
    assertEquals(2048, Limits.DEFAULT_VECTOR_CAPACITY);
  }

  @Test
  void layoutsHaveStableValueIdentities() {
    assertEquals(VectorLayout.fixedWidth(4, true), VectorLayout.fixedWidth(4, true));
    assertEquals(
        VectorLayout.fixedWidth(4, true).hashCode(), VectorLayout.fixedWidth(4, true).hashCode());
    assertEquals(VectorLayout.booleanLayout(false), VectorLayout.booleanLayout(false));
    assertEquals(VectorLayout.utf8(), VectorLayout.utf8());
    assertEquals(VectorLayout.internalId(), VectorLayout.internalId());
    assertEquals(VectorLayout.unsupported("LIST"), VectorLayout.unsupported("LIST"));

    assertNotEquals(VectorLayout.fixedWidth(4, true), VectorLayout.fixedWidth(8, true));
    assertNotEquals(VectorLayout.fixedWidth(4, true), VectorLayout.fixedWidth(4, false));
    assertNotEquals(VectorLayout.fixedWidth(4, false), VectorLayout.booleanLayout(false));
    assertNotEquals(VectorLayout.utf8(), VectorLayout.internalId());
    assertNotEquals(VectorLayout.unsupported("LIST"), VectorLayout.unsupported("STRUCT"));
  }

  @Test
  void fixedWidthAcceptsEveryWidthFromOneToSixtyFour() {
    assertEquals(1, VectorLayout.fixedWidth(1, false).byteWidth());
    assertEquals(64, VectorLayout.fixedWidth(64, false).byteWidth());
    assertThrows(IllegalArgumentException.class, () -> VectorLayout.fixedWidth(0, false));
    assertThrows(IllegalArgumentException.class, () -> VectorLayout.fixedWidth(65, false));
    assertThrows(IllegalArgumentException.class, () -> VectorLayout.fixedWidth(-4, false));
  }

  @Test
  void sizingIsExact() {
    assertEquals(40, VectorLayout.fixedWidth(4, false).dataBytes(10));
    assertEquals(10, VectorLayout.fixedWidth(1, true).dataBytes(10));
    // Boolean values are a bit-packed bitmap: (capacity + 7) >>> 3 bytes.
    assertEquals(2, VectorLayout.booleanLayout(true).dataBytes(10));
    assertEquals(1, VectorLayout.booleanLayout(false).dataBytes(1));

    // Validity is (capacity + 7) >>> 3 bytes for nullable layouts and zero otherwise.
    assertEquals(2, VectorLayout.fixedWidth(4, true).validityBytes(9));
    assertEquals(2, VectorLayout.booleanLayout(true).validityBytes(16));
    assertEquals(0, VectorLayout.fixedWidth(4, false).validityBytes(9));

    // UTF-8 offsets are (capacity + 1) * 4.
    assertEquals(44, VectorLayout.utf8().offsetBytes(10));
    assertEquals(0, VectorLayout.utf8().tableIdBytes(10));
    assertEquals(0, VectorLayout.utf8().idOffsetBytes(10));

    // Internal-ID components are capacity * 8 each.
    assertEquals(80, VectorLayout.internalId().tableIdBytes(10));
    assertEquals(80, VectorLayout.internalId().idOffsetBytes(10));
    assertEquals(0, VectorLayout.internalId().offsetBytes(10));
  }

  @Test
  void cursorGrownFormsHaveNoFixedDataRegion() {
    assertThrows(IllegalStateException.class, () -> VectorLayout.utf8().dataBytes(10));
    assertThrows(IllegalStateException.class, () -> VectorLayout.internalId().dataBytes(10));
    assertThrows(IllegalStateException.class, () -> VectorLayout.unsupported("LIST").dataBytes(10));
  }

  @Test
  void typedAccessorsRejectTheWrongForm() {
    assertThrows(IllegalStateException.class, () -> VectorLayout.utf8().byteWidth());
    assertThrows(IllegalStateException.class, () -> VectorLayout.booleanLayout(true).byteWidth());
    assertThrows(IllegalStateException.class, () -> VectorLayout.internalId().unsupportedKind());
    assertThrows(
        IllegalStateException.class, () -> VectorLayout.fixedWidth(2, false).unsupportedKind());
  }

  @Test
  void capacitiesOutsideOneToABillionAreRejected() {
    VectorLayout layout = VectorLayout.fixedWidth(4, true);
    assertThrows(IllegalArgumentException.class, () -> VectorLayout.checkCapacity(0));
    assertThrows(IllegalArgumentException.class, () -> VectorLayout.checkCapacity(-1));
    assertThrows(IllegalArgumentException.class, () -> VectorLayout.checkCapacity(1_000_000_001));
    for (int capacity : new int[] {0, -1, 1_000_000_001}) {
      assertThrows(IllegalArgumentException.class, () -> layout.dataBytes(capacity));
      assertThrows(IllegalArgumentException.class, () -> layout.validityBytes(capacity));
      assertThrows(IllegalArgumentException.class, () -> layout.offsetBytes(capacity));
      assertThrows(IllegalArgumentException.class, () -> layout.tableIdBytes(capacity));
      assertThrows(IllegalArgumentException.class, () -> layout.idOffsetBytes(capacity));
    }
  }

  @Test
  void rejectionsAndSizingNeverReserveMemory() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(1, metrics);
    VectorLayout layout = VectorLayout.fixedWidth(4, true);
    assertThrows(IllegalArgumentException.class, () -> layout.dataBytes(0));
    assertThrows(IllegalArgumentException.class, () -> VectorLayout.checkCapacity(2_000_000_000));
    assertEquals(0, metrics.snapshot().currentBytes());
    assertEquals(0, metrics.snapshot().reservedBytes());
    assertEquals(0, governor.metrics().snapshot().ownersAllocated());
    assertTrue(layout.isSupported());
    assertFalse(VectorLayout.unsupported("MAP").isSupported());
  }

  @Test
  void physicalTypesMapToTheirExecutionLayouts() {
    for (PhysicalTypeId type : PhysicalTypeId.values()) {
      VectorLayout layout = VectorLayout.forPhysicalType(type);
      switch (type) {
        case BOOL -> assertEquals(VectorLayout.booleanLayout(true), layout);
        case INT64,
            INT32,
            INT16,
            INT8,
            UINT64,
            UINT32,
            UINT16,
            UINT8,
            INT128,
            UINT128,
            INTERVAL,
            DOUBLE,
            FLOAT ->
            assertEquals(VectorLayout.fixedWidth(type.width(), true), layout, type.name());
        case STRING, JSON -> assertEquals(VectorLayout.utf8(true), layout, type.name());
        case INTERNAL_ID -> assertEquals(VectorLayout.internalId(), layout);
        default -> assertEquals(VectorLayout.unsupported(type.name()), layout, type.name());
      }
    }
    assertEquals(8, VectorLayout.forPhysicalType(PhysicalTypeId.DOUBLE).byteWidth());
    assertEquals(2, VectorLayout.forPhysicalType(PhysicalTypeId.UINT16).byteWidth());
    assertEquals(16, VectorLayout.forPhysicalType(PhysicalTypeId.INT128).byteWidth());
  }
}
