package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.IntVector;
import org.junit.jupiter.api.Test;

/**
 * The publication boundary's unit contract: which layouts publish, wrapper accounting, address and
 * byte identity with the vector's own leases, field metadata, and the close independence matrix.
 * The full Arrow/FFM/Vector API/emitted-stage round trip lives in the spike acceptance harness.
 */
class ArrowVectorViewTest {

  @Test
  void nullableFixedWidthPublishesTheVectorBuffersWithoutCopying() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("view-nullable", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), 8, state, governor, scope);
      for (int i = 0; i < 8; i++) {
        vector.setFloat(i, i * 1.5f);
      }
      vector.setNull(3);
      vector.setNull(6);
      vector.setBaseAndCount(0, 8);
      try (BufferLease dataLease = vectorPublicationLease(vector, 0);
          BufferLease validityLease = vectorPublicationLease(vector, 1);
          ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
        // A small vector's buffers may share one owner: compare with each buffer's own range.
        MemorySegment data = publicationSegment(vector, 0, dataLease);
        MemorySegment validity = publicationSegment(vector, 1, validityLease);
        assertEquals(1, metrics.snapshot().arrowWrappers());
        assertEquals(8, view.valueCount());
        assertEquals(2, view.nullCount());
        assertEquals(data.byteSize(), view.retainedDataBytes());
        assertEquals(validity.byteSize(), view.retainedValidityBytes());
        // Boundary identity: the wrapper reads exactly the buffer bytes, at the buffer addresses.
        assertEquals(data.address(), view.dataAddressForDiagnostics());
        assertEquals(validity.address(), view.validityAddressForDiagnostics());
        IntVector ints = (IntVector) view.arrowVector();
        assertEquals(8, ints.getValueCount());
        for (int i = 0; i < 8; i++) {
          assertEquals(vector.isNull(i), ints.isNull(i));
          if (!vector.isNull(i)) {
            assertEquals(vector.getFloat(i), Float.intBitsToFloat(ints.get(i)));
          }
        }
        assertWrapperBytesMatch(view, data);
      }
      vector.close();
      assertEquals(1, metrics.snapshot().arrowWrappers());
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void nonNullablePublishesNoValidityBuffer() {
    try (MemoryScope scope = MemoryScope.create("view-dense", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, false), 4, state, governor, scope);
      vector.setLong(0, Long.MIN_VALUE);
      vector.setLong(3, 42);
      vector.setBaseAndCount(0, 4);
      try (ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
        assertEquals(0, view.nullCount());
        assertEquals(0, view.retainedValidityBytes());
        assertThrows(IllegalStateException.class, view::validityAddressForDiagnostics);
        BigIntVector longs = (BigIntVector) view.arrowVector();
        assertEquals(Long.MIN_VALUE, longs.get(0));
        assertEquals(42, longs.get(3));
        for (int i = 0; i < 4; i++) {
          assertEquals(vector.getLong(i), longs.get(i));
        }
      }
      vector.close();
    }
  }

  @Test
  void booleanLayoutPublishesAsBitVector() {
    try (MemoryScope scope = MemoryScope.create("view-bool", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(20, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.booleanLayout(true), 20, state, governor, scope);
      vector.setBoolean(0, true);
      vector.setBoolean(7, true);
      vector.setBoolean(8, true);
      vector.setNull(9);
      vector.setBaseAndCount(0, 20);
      try (ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
        BitVector bits = (BitVector) view.arrowVector();
        assertEquals(20, view.valueCount());
        assertEquals(1, view.nullCount());
        for (int i = 0; i < 20; i++) {
          if (vector.isNull(i)) {
            assertTrue(bits.isNull(i));
          } else {
            assertEquals(vector.getBoolean(i), bits.get(i) != 0);
          }
        }
      }
      vector.close();
    }
  }

  @Test
  void unsupportedLayoutsFailBeforeAnyRetainOrWrapper() {
    try (MemoryScope scope = MemoryScope.create("view-unsupported", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector utf8 = ValueVector.allocate(VectorLayout.utf8(true), 4, state, governor, scope);
      utf8.appendUtf8(0, "abc".getBytes(StandardCharsets.UTF_8));
      ValueVector ids = ValueVector.allocate(VectorLayout.internalId(), 4, state, governor, scope);
      ids.setId(0, new InternalId(1, 2));
      ValueVector narrow =
          ValueVector.allocate(VectorLayout.fixedWidth(3, false), 4, state, governor, scope);
      try {
        assertThrows(
            UnsupportedFeatureException.class, () -> ArrowVectorView.retain(utf8, metrics));
        assertThrows(UnsupportedFeatureException.class, () -> ArrowVectorView.retain(ids, metrics));
        assertThrows(
            UnsupportedFeatureException.class, () -> ArrowVectorView.retain(narrow, metrics));
        // No side effects: no wrapper was recorded and every vector is still fully usable.
        assertEquals(0, metrics.snapshot().arrowWrappers());
        assertEquals(3, utf8.utf8Length(0));
        assertEquals(new InternalId(1, 2), ids.getId(0));
        narrow.setByte(1, (byte) 7);
        assertEquals(7, narrow.getByte(1));
      } finally {
        utf8.close();
        ids.close();
        narrow.close();
      }
    }
  }

  @Test
  void nullableSlicesNeedByteAlignedValidityBases() {
    try (MemoryScope scope = MemoryScope.create("view-slice", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(16, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), 16, state, governor, scope);
      for (int i = 0; i < 16; i++) {
        vector.setFloat(i, i);
      }
      vector.setNull(3);
      vector.setNull(9);
      ValueVector misaligned = vector.slice(1, 8);
      ValueVector aligned = vector.slice(8, 8);
      try {
        assertThrows(
            UnsupportedFeatureException.class, () -> ArrowVectorView.retain(misaligned, metrics));
        assertEquals(0, metrics.snapshot().arrowWrappers());
        try (ArrowVectorView view = ArrowVectorView.retain(aligned, metrics)) {
          // The slice window is rows 8..15; row 9 is its only null.
          assertEquals(8, view.valueCount());
          assertEquals(1, view.nullCount());
          assertEquals(1, metrics.snapshot().arrowWrappers());
          IntVector ints = (IntVector) view.arrowVector();
          assertTrue(ints.isNull(1));
          assertEquals(8.0f, Float.intBitsToFloat(ints.get(0)));
          assertEquals(15.0f, Float.intBitsToFloat(ints.get(7)));
        }
      } finally {
        misaligned.close();
        aligned.close();
        vector.close();
      }
    }
  }

  @Test
  void fieldNodeCountExposesTheDeclaredLogicalCount() {
    try (MemoryScope scope = MemoryScope.create("view-count", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 8, state, governor, scope);
      vector.setFloat(0, 9.5f);
      vector.setFloat(1, -9.5f);
      vector.setFloat(2, 3.25f);
      vector.setBaseAndCount(0, 3);
      try (ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
        // The field node carries exactly the declared logical range, never the physical capacity.
        assertEquals(3, view.valueCount());
        IntVector ints = (IntVector) view.arrowVector();
        assertEquals(3, ints.getValueCount());
      }
      vector.close();
    }
  }

  @Test
  void vectorAccessAndSelectionConversionNeverCreateWrappers() {
    try (MemoryScope scope = MemoryScope.create("view-no-wrapper", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 8, state, governor, scope);
      vector.setFloat(0, 1.0f);
      assertEquals(1.0f, vector.getFloat(0));
      assertEquals(1.0f, vector.dataSnapshot().getAtIndex(NativeLayouts.LE_FLOAT, 0));
      try (SelectionVector mask =
              SelectionVector.bitmask(new long[] {0b1010L}, 2, 8, governor, scope);
          SelectionVector destination = SelectionVector.uninitialized(8, governor, scope)) {
        mask.convertTo(SelectionForm.INDEXED, destination, metrics);
        assertEquals(2, destination.selectedCount());
      }
      assertEquals(0, metrics.snapshot().arrowWrappers());
      try (ArrowVectorView ignored = ArrowVectorView.retain(vector, metrics)) {
        assertEquals(1, metrics.snapshot().arrowWrappers());
      }
      vector.close();
    }
  }

  @Test
  void wrapperCloseLeavesVectorLeasesResultRetainsAndOwnersIntact() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope queryScope = MemoryScope.create("view-close", ScopeRole.QUERY);
        MemoryScope resultScope = MemoryScope.create("view-result", ScopeRole.RESULT)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(4, governor, queryScope);
      ValueVector vector = adoptedNullableFloats(allocator, 4, governor, queryScope);
      vector.setFloat(2, 7.5f);
      vector.setBaseAndCount(0, 4);
      List<MemoryOwner> owners = ownersOf(vector);
      BufferLease resultRetain = owners.get(0).lease(resultScope);
      BufferLease vectorLease = owners.get(0).lease(queryScope);
      try {
        ArrowVectorView view = ArrowVectorView.retain(vector, metrics);
        // Wrapper-first close: vector leases, the result retain, and the owners stay authoritative.
        view.close();
        view.close();
        assertEquals(7.5f, vector.getFloat(2));
        assertEquals(7.5f, vectorLease.segment().getAtIndex(NativeLayouts.LE_FLOAT, 2));
        assertEquals(7.5f, resultRetain.segment().getAtIndex(NativeLayouts.LE_FLOAT, 2));
      } finally {
        vectorLease.close();
        resultRetain.close();
        vector.close();
        for (MemoryOwner owner : owners) {
          owner.close();
        }
      }
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void vectorCloseBeforeViewCloseKeepsTheWrapperReadable() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("view-order", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(2, governor, scope);
      ValueVector vector = adoptedNullableFloats(allocator, 2, governor, scope);
      vector.setFloat(1, 4.5f);
      vector.setBaseAndCount(0, 2);
      List<MemoryOwner> owners = ownersOf(vector);
      ArrowVectorView view = ArrowVectorView.retain(vector, metrics);
      IntVector ints = (IntVector) view.arrowVector();
      vector.close();
      // The view's own retains keep the bytes alive; the wrapper still reads the same values.
      assertEquals(4.5f, Float.intBitsToFloat(ints.get(1)));
      view.close();
      for (MemoryOwner owner : owners) {
        owner.close();
      }
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void emptyLogicalInputStillPublishesPhysicalBuffers() {
    try (MemoryScope scope = MemoryScope.create("view-empty", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), 4, state, governor, scope);
      vector.setBaseAndCount(0, 0);
      try (ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
        // Empty logical input exports as an empty field node, while the physical data window is
        // still the vector's full buffer and stays zero-copy.
        assertEquals(0, view.valueCount());
        assertEquals(0, view.nullCount());
        assertEquals(16, view.arrowVector().getDataBuffer().capacity());
        assertEquals(16, view.retainedDataBytes());
      }
      vector.close();
    }
  }

  @Test
  void contaminatedSliceTailsAreRejectedBeforeAnyRetain() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("view-tail", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), 8, state, governor, scope);
      for (int i = 0; i < 8; i++) {
        vector.setLong(i, 100L + i);
      }
      ValueVector slice = vector.slice(0, 3);
      try {
        // The exposed count is three and the shared tail byte carries live parent rows 3..7.
        // Publication rejects the window instead of copying validity bytes (or mutating the
        // parent): the producer clears the tail first.
        IllegalStateException rejected =
            assertThrows(IllegalStateException.class, () -> ArrowVectorView.retain(slice, metrics));
        assertTrue(
            rejected.getMessage().contains("clear the publication tail"),
            "diagnostic must name the producer-side fix: " + rejected.getMessage());
        assertEquals(0, metrics.snapshot().interopCopyBytes(), "no interop copy may occur");
        assertEquals(0, allocator.getAllocatedMemory(), "the reject must retain nothing");
      } finally {
        slice.close();
        vector.close();
      }
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void clearedSliceTailsPublishZeroCopy() {
    try (MemoryScope scope = MemoryScope.create("view-tail-cleared", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), 8, state, governor, scope);
      for (int i = 0; i < 8; i++) {
        vector.setLong(i, 100L + i);
      }
      ValueVector slice = vector.slice(0, 3);
      // The producer clears the shared tail above its exposed count, so publication stays
      // byte-for-byte zero-copy.
      slice.clearPublicationTail();
      try (ArrowVectorView view = ArrowVectorView.retain(slice, metrics)) {
        assertEquals(3, view.valueCount());
        assertEquals(0, view.nullCount());
        assertEquals(0, metrics.snapshot().interopCopyBytes());
        BigIntVector longs = (BigIntVector) view.arrowVector();
        long lastByte = longs.getValidityBuffer().getByte(0) & 0xFF;
        assertEquals(0, lastByte & 0b11111000, "bits above the exposed count must be zero");
        assertEquals(0b00000111, lastByte & 0b00000111, "the exposed rows stay valid");
        for (int i = 0; i < 3; i++) {
          assertEquals(100L + i, longs.get(i));
        }
      } finally {
        slice.close();
        vector.close();
      }
    }
  }

  @Test
  void shiftedNullableTailRejectsThenRepairsWindowRelatively() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    MemoryMetrics metrics = governor.metrics();
    try (MemoryScope scope = MemoryScope.create("view-shifted-tail", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(16, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), 16, state, governor, scope);
      try {
        for (int i = 0; i < 16; i++) {
          vector.setLong(i, 100L + i);
        }
        ValueVector slice = vector.slice(8, 3);
        // The vector's lease plus the slice's own lease: the reject must add no publication
        // authority on top of this baseline.
        int leasesBeforeReject = vector.valueBufferForPublication().owner().activeLeases();
        try {
          // All-valid parent rows continue past the exposed count, so the shared tail byte holds
          // absolute rows 11..15 and publication rejects the window before any retain.
          IllegalStateException rejected =
              assertThrows(
                  IllegalStateException.class, () -> ArrowVectorView.retain(slice, metrics));
          assertTrue(
              rejected.getMessage().contains("clear the publication tail"),
              "diagnostic must name the producer-side fix: " + rejected.getMessage());
          assertEquals(0, metrics.snapshot().interopCopyBytes(), "no interop copy may occur");
          assertEquals(
              leasesBeforeReject,
              vector.valueBufferForPublication().owner().activeLeases(),
              "the reject retains nothing beyond the existing leases");
          // The window-aware repair clears exactly the shared-byte tail bits: the exposed rows
          // stay valid, parent rows 11..15 become null, and no other row changes.
          slice.clearPublicationTail();
          try (ArrowVectorView view = ArrowVectorView.retain(slice, metrics)) {
            assertEquals(3, view.valueCount());
            assertEquals(0, view.nullCount());
            BigIntVector longs = (BigIntVector) view.arrowVector();
            long lastByte = longs.getValidityBuffer().getByte(0) & 0xFF;
            assertEquals(0, lastByte & 0b11111000, "bits above the exposed count must be zero");
            assertEquals(0b00000111, lastByte & 0b00000111, "the exposed rows stay valid");
            for (int i = 0; i < 3; i++) {
              assertEquals(100L + 8 + i, longs.get(i));
            }
          }
          for (int i = 11; i < 16; i++) {
            assertTrue(vector.isNull(i), "shared-byte tail rows cleared in the parent view");
          }
          for (int i = 0; i < 11; i++) {
            assertFalse(vector.isNull(i), "rows outside the shared byte are untouched");
          }
        } finally {
          slice.close();
        }
      } finally {
        vector.close();
      }
    }
    // The scope close released the owners; every byte must be accounted for.
    assertEquals(0, governor.metrics().snapshot().currentBytes());
  }

  @Test
  void publicationRetainFailureRollsBackTheDataRetain() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    MemoryMetrics metrics = governor.metrics();
    try (MemoryScope scope = MemoryScope.create("view-retain-rollback", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), 8, state, governor, scope);
      try {
        // The data retain succeeds, then the validity retain fails because its owner closed;
        // the transaction must release the data retain through PublicationRetain.close(), which
        // is what decrements the owner's authority. Closing the raw ArrowBuf instead would leave
        // activeLeases stranded and defer physical release forever.
        vector.validityBufferForPublication().owner().close();
        assertThrows(IllegalStateException.class, () -> ArrowVectorView.retain(vector, metrics));
        assertEquals(
            1,
            vector.valueBufferForPublication().owner().activeLeases(),
            "only the vector's own lease may remain after the failed publication");
      } finally {
        vector.close();
      }
    }
    // The scope close released the still-open data owner; every byte must be accounted for.
    assertEquals(0, governor.metrics().snapshot().currentBytes());
  }

  @Test
  void shiftedNonNullableWindowPublishesThePhysicalRemainder() {
    try (MemoryScope scope = MemoryScope.create("view-shifted", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 8, state, governor, scope);
      try {
        for (int i = 0; i < 8; i++) {
          vector.setInt(i, 10 + i);
        }
        // Producers declare a shifted window with setBaseAndCount; the wrapper publishes the rows
        // remaining from the base instead of slicing capacity rows past the retained buffer.
        vector.setBaseAndCount(2, 3);
        try (ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
          assertEquals(3, view.valueCount());
          assertEquals(vector.dataSnapshot().address() + 8L, view.dataAddressForDiagnostics());
          assertEquals(24, view.arrowVector().getDataBuffer().capacity());
          IntVector ints = (IntVector) view.arrowVector();
          for (int i = 0; i < 3; i++) {
            assertEquals(10 + 2 + i, ints.get(i));
          }
        }
      } finally {
        vector.close();
      }
    }
  }

  @Test
  void shiftedNullableWindowStaysInBounds() {
    try (MemoryScope scope = MemoryScope.create("view-shifted-null", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(16, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), 16, state, governor, scope);
      try {
        for (int i = 0; i < 16; i++) {
          vector.setInt(i, 100 + i);
        }
        vector.setNull(9);
        vector.setBaseAndCount(8, 8);
        try (ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
          assertEquals(8, view.valueCount());
          assertEquals(1, view.nullCount());
          assertEquals(vector.dataSnapshot().address() + 32L, view.dataAddressForDiagnostics());
          assertEquals(vector.validityData().address() + 1L, view.validityAddressForDiagnostics());
          IntVector ints = (IntVector) view.arrowVector();
          for (int i = 0; i < 8; i++) {
            assertEquals(i == 1, ints.isNull(i));
            if (i != 1) {
              assertEquals(100 + 8 + i, ints.get(i));
            }
          }
        }
      } finally {
        vector.close();
      }
    }
  }

  @Test
  void cleanTailsStayByteForByteZeroCopy() {
    try (MemoryScope scope = MemoryScope.create("view-clean-tail", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(12, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), 12, state, governor, scope);
      for (int i = 0; i < 12; i++) {
        vector.setFloat(i, i);
      }
      vector.setNull(5);
      vector.setBaseAndCount(0, 12);
      // 12 % 8 != 0, but every bit above the declared count is already zero (the allocation and
      // reset contract), so publication stays byte-for-byte zero-copy.
      try (ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
        assertEquals(12, view.valueCount());
        assertEquals(1, view.nullCount());
        assertEquals(0, metrics.snapshot().interopCopyBytes());
        IntVector ints = (IntVector) view.arrowVector();
        int lastByte = ints.getValidityBuffer().getByte(1) & 0xFF;
        assertEquals(0, lastByte & 0b11110000, "bits above the exposed count must be zero");
      }
      vector.close();
    }
  }

  /**
   * The wrapper's data bytes equal the vector's data segment byte for byte over the published
   * window. The test reads the Arrow buffer only through public typed access, never through any
   * raw-address API; address identity is asserted via the view's diagnostics helpers.
   */
  private static void assertWrapperBytesMatch(ArrowVectorView view, MemorySegment dataSegment) {
    IntVector ints = (IntVector) view.arrowVector();
    long bytes = view.valueCount() * 4L;
    for (long i = 0; i < bytes; i++) {
      int wrapperByte = ints.getDataBuffer().getByte(i) & 0xFF;
      int vectorByte = dataSegment.get(ValueLayout.JAVA_BYTE, i) & 0xFF;
      assertEquals(vectorByte, wrapperByte, "byte " + i);
    }
  }

  private static ValueVector adoptedNullableFloats(
      BufferAllocator allocator, int capacity, MemoryGovernor governor, MemoryScope scope) {
    DataChunkState state = DataChunkState.create(capacity, governor, scope);
    MemoryOwner data =
        MemoryOwner.allocate(allocator, capacity * 4L, MemoryPurpose.DATA, governor, scope);
    MemoryOwner validity =
        MemoryOwner.allocate(
            allocator, (capacity + 7L) >>> 3, MemoryPurpose.VALIDITY, governor, scope);
    // Adopted buffers arrive with garbage bits; start all-valid without touching publication tails.
    try (BufferLease validityLease = validity.lease()) {
      validityLease.segment().fill((byte) 0);
    }
    ValueVector vector =
        ValueVector.adoptBuffers(
            VectorLayout.fixedWidth(4, true),
            capacity,
            state,
            List.of(data, validity),
            governor,
            scope);
    for (int i = 0; i < capacity; i++) {
      vector.setNonNull(i);
    }
    return vector;
  }

  private static List<MemoryOwner> ownersOf(ValueVector vector) {
    // Publication-boundary access is package-private; tests in this package may use it.
    return List.of(
        vector.valueBufferForPublication().owner(), vector.validityBufferForPublication().owner());
  }

  /** The range of buffer {@code which} (0 data, 1 validity) through {@code lease}. */
  private static MemorySegment publicationSegment(
      ValueVector vector, int which, BufferLease lease) {
    MemoryOwner.Member member =
        which == 0 ? vector.valueBufferForPublication() : vector.validityBufferForPublication();
    return member.segment(lease);
  }

  private static BufferLease vectorPublicationLease(ValueVector vector, int which) {
    MemoryOwner owner =
        which == 0
            ? vector.valueBufferForPublication().owner()
            : vector.validityBufferForPublication().owner();
    return owner.lease();
  }
}
