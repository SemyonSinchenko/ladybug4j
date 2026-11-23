package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.IntervalMath;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.List;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/**
 * The concrete vector shell: typed little-endian access, validity, zero-copy slices, close orders,
 * UTF-8 auxiliary growth, internal-ID import, and side-effect-free nested rejection.
 */
class ValueVectorTest {

  @Test
  void fixedWidthTypedAccessRoundTrips() {
    long allocatorBaseline = VectorAllocators.allocator().getAllocatedMemory();
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);

      ValueVector bytes =
          ValueVector.allocate(VectorLayout.fixedWidth(1, false), 4, state, governor, scope);
      bytes.setByte(0, (byte) -1);
      assertEquals(-1, bytes.getByte(0));
      bytes.close();

      ValueVector shorts =
          ValueVector.allocate(VectorLayout.fixedWidth(2, false), 4, state, governor, scope);
      shorts.setShort(3, Short.MIN_VALUE);
      assertEquals(Short.MIN_VALUE, shorts.getShort(3));
      shorts.close();

      ValueVector ints =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), 4, state, governor, scope);
      ints.setInt(1, 123456789);
      assertEquals(123456789, ints.getInt(1));
      ints.close();

      ValueVector longs =
          ValueVector.allocate(VectorLayout.fixedWidth(8, false), 4, state, governor, scope);
      longs.setLong(2, Long.MIN_VALUE);
      assertEquals(Long.MIN_VALUE, longs.getLong(2));
      longs.close();

      ValueVector floats =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 4, state, governor, scope);
      floats.setFloat(0, 1.5f);
      assertEquals(1.5f, floats.getFloat(0));
      floats.close();

      ValueVector doubles =
          ValueVector.allocate(VectorLayout.fixedWidth(8, false), 4, state, governor, scope);
      doubles.setDouble(3, -2.5d);
      assertEquals(-2.5d, doubles.getDouble(3));
      doubles.close();
    }
    // The factory path allocates from the shared vector allocator; return-to-baseline is asserted
    // against that allocator after the scope released the owners, not a test-local allocator the
    // factory path never uses.
    assertEquals(allocatorBaseline, VectorAllocators.allocator().getAllocatedMemory());
  }

  @Test
  void intervalValuesAreSixteenNativeBytes() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(
              VectorLayout.forPhysicalType(PhysicalTypeId.INTERVAL), 4, state, governor, scope);
      long word0 = IntervalMath.word0(1, -2);
      assertEquals(0xFFFFFFFE00000001L, word0);
      vector.setInt128(0, word0, 3);
      byte[] expected = {1, 0, 0, 0, -2, -1, -1, -1, 3, 0, 0, 0, 0, 0, 0, 0};
      for (int i = 0; i < expected.length; i++) {
        assertEquals(expected[i], vector.dataSnapshot().get(ValueLayout.JAVA_BYTE, i));
      }
      assertEquals(word0, vector.int128Low(0));
      assertEquals(3, vector.int128High(0));
      vector.close();
    }
  }

  @Test
  void extremeIntervalFieldsAreValuesNextToANull() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(
              VectorLayout.forPhysicalType(PhysicalTypeId.INTERVAL), 4, state, governor, scope);
      long lowest = IntervalMath.word0(Integer.MIN_VALUE, Integer.MIN_VALUE);
      long highest = IntervalMath.word0(Integer.MAX_VALUE, Integer.MAX_VALUE);
      vector.setInt128(0, lowest, Long.MIN_VALUE);
      vector.setNull(1);
      vector.setInt128(2, highest, Long.MAX_VALUE);
      assertEquals(Integer.MIN_VALUE, IntervalMath.months(vector.int128Low(0)));
      assertEquals(Integer.MIN_VALUE, IntervalMath.days(vector.int128Low(0)));
      assertEquals(Long.MIN_VALUE, vector.int128High(0));
      assertEquals(Integer.MAX_VALUE, IntervalMath.months(vector.int128Low(2)));
      assertEquals(Integer.MAX_VALUE, IntervalMath.days(vector.int128Low(2)));
      assertEquals(Long.MAX_VALUE, vector.int128High(2));
      assertFalse(vector.isNull(0));
      assertTrue(vector.isNull(1));
      assertFalse(vector.isNull(2));
      vector.close();
    }
  }

  @Test
  void typedAccessIsExplicitLittleEndian() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector longs =
          ValueVector.allocate(VectorLayout.fixedWidth(8, false), 4, state, governor, scope);
      longs.setLong(0, 0x0102030405060708L);
      MemorySegment data = longs.dataSnapshot();
      assertEquals(0x08, data.get(ValueLayout.JAVA_BYTE, 0));
      assertEquals(0x07, data.get(ValueLayout.JAVA_BYTE, 1));
      assertEquals(0x01, data.get(ValueLayout.JAVA_BYTE, 7));

      ValueVector ints =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 4, state, governor, scope);
      ints.setInt(1, 0x0A0B0C0D);
      assertEquals(0x0D, ints.dataSnapshot().get(ValueLayout.JAVA_BYTE, 4));
      assertEquals(0x0A, ints.dataSnapshot().get(ValueLayout.JAVA_BYTE, 7));

      ValueVector floats =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 4, state, governor, scope);
      floats.setFloat(0, Float.intBitsToFloat(0x00800000));
      assertEquals(0x00, floats.dataSnapshot().get(ValueLayout.JAVA_BYTE, 3));

      ValueVector doubles =
          ValueVector.allocate(VectorLayout.fixedWidth(8, false), 4, state, governor, scope);
      doubles.setDouble(0, 1.0d);
      // 1.0 double bits are 0x3FF0000000000000; the high byte sits last in little-endian order.
      assertEquals(0x3F, doubles.dataSnapshot().get(ValueLayout.JAVA_BYTE, 7));
      assertEquals(0x00, doubles.dataSnapshot().get(ValueLayout.JAVA_BYTE, 0));

      longs.close();
      ints.close();
      floats.close();
      doubles.close();
    }
  }

  @Test
  void booleanValuesAreBitPackedLsbFirst() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(20, governor, scope);
      ValueVector booleans =
          ValueVector.allocate(VectorLayout.booleanLayout(true), 20, state, governor, scope);
      booleans.setBoolean(0, true);
      booleans.setBoolean(7, true);
      booleans.setBoolean(8, true);
      booleans.setBoolean(15, false);
      booleans.setBoolean(16, true);
      assertTrue(booleans.getBoolean(0));
      assertTrue(booleans.getBoolean(7));
      assertTrue(booleans.getBoolean(8));
      assertFalse(booleans.getBoolean(15));
      assertTrue(booleans.getBoolean(16));
      assertFalse(booleans.getBoolean(1));
      // LSB-first bitmap: byte 0 holds bits 0..7, byte 1 holds bit 8 in its lowest bit.
      assertEquals(0x81, booleans.dataSnapshot().get(ValueLayout.JAVA_BYTE, 0) & 0xFF);
      assertEquals(0x01, booleans.dataSnapshot().get(ValueLayout.JAVA_BYTE, 1) & 0xFF);
      assertEquals(0x01, booleans.dataSnapshot().get(ValueLayout.JAVA_BYTE, 2) & 0xFF);
      booleans.close();
    }
  }

  @Test
  void nullSemanticsFollowArrowPolarity() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(9, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), 9, state, governor, scope);
      for (int i = 0; i < 9; i++) {
        assertFalse(vector.isNull(i));
      }
      vector.setNull(2);
      vector.setNull(8);
      assertTrue(vector.isNull(2));
      assertTrue(vector.isNull(8));
      assertFalse(vector.isNull(1));
      vector.setNonNull(2);
      assertFalse(vector.isNull(2));
      vector.close();

      // Fresh allocation publishes all-valid validity with a zeroed tail (9 of 16 bits).
      ValueVector fresh =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), 9, state, governor, scope);
      assertEquals(0xFF, fresh.validityData().get(ValueLayout.JAVA_BYTE, 0) & 0xFF);
      assertEquals(0x01, fresh.validityData().get(ValueLayout.JAVA_BYTE, 1) & 0xFF);
      fresh.close();

      ValueVector required =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 9, state, governor, scope);
      assertFalse(required.isNull(0));
      assertThrows(IllegalStateException.class, () -> required.setNull(0));
      assertThrows(IllegalStateException.class, () -> required.setNonNull(0));
      assertThrows(IllegalStateException.class, required::validityData);
      required.close();
    }
  }

  @Test
  void logicalBaseAndCountAreCheckedAndTranslated() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 8, state, governor, scope);
      assertEquals(0, vector.base());
      assertEquals(0, vector.count());
      vector.setInt(3, 99);
      vector.setBaseAndCount(3, 2);
      assertEquals(3, vector.base());
      assertEquals(2, vector.count());
      // Row indexes are relative to the logical base.
      assertEquals(99, vector.getInt(0));
      assertThrows(IndexOutOfBoundsException.class, () -> vector.setBaseAndCount(-1, 1));
      assertThrows(IndexOutOfBoundsException.class, () -> vector.setBaseAndCount(7, 2));
      assertThrows(IndexOutOfBoundsException.class, () -> vector.getInt(8));
      assertThrows(IndexOutOfBoundsException.class, () -> vector.getInt(-1));
      vector.close();
    }
  }

  @Test
  void slicesAreZeroCopyAndComposeTheirOffsets() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(1, true), 8, state, governor, scope);
      for (int i = 0; i < 8; i++) {
        vector.setByte(i, (byte) (i + 1));
      }
      vector.setNull(4);

      long dataAddress = vector.dataSnapshot().address();
      ValueVector full = vector.slice(0, 8);
      ValueVector tail = vector.slice(6, 2);
      ValueVector unaligned = vector.slice(3, 2);
      ValueVector empty = vector.slice(8, 0);
      assertEquals(8, full.capacity());
      assertEquals(2, tail.capacity());
      assertEquals(0, empty.capacity());
      assertEquals(dataAddress, unaligned.dataSnapshot().address());

      assertEquals(7, tail.getByte(0));
      assertEquals(8, tail.getByte(1));
      assertEquals(4, unaligned.getByte(0));
      assertEquals(5, unaligned.getByte(1));
      assertFalse(unaligned.isNull(0));
      assertFalse(vector.isNull(3));

      // Slices of slices accumulate the byte and validity bit offsets.
      ValueVector nested = full.slice(4, 3);
      assertTrue(nested.isNull(0));
      assertEquals(5, nested.getByte(0));
      assertFalse(nested.isNull(1));

      // Empty slices expose nothing but stay usable.
      assertEquals(0, empty.count());
      assertThrows(IndexOutOfBoundsException.class, () -> empty.getByte(0));

      assertThrows(IndexOutOfBoundsException.class, () -> vector.slice(-1, 1));
      assertThrows(IndexOutOfBoundsException.class, () -> vector.slice(7, 2));
      vector.close();
      full.close();
      tail.close();
      unaligned.close();
      empty.close();
      nested.close();
    }
  }

  @Test
  void aSliceOutlivesItsVectorThroughItsOwnLeases() {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 4, state, governor, scope);
      vector.setInt(2, 4242);
      ValueVector slice = vector.slice(1, 3);
      vector.close();
      vector.close();
      // The slice keeps the memory alive and readable after the vector closed.
      assertEquals(4242, slice.getInt(1));
      slice.close();
      // The scope owns the buffers; physical release waits for scope close.
      scope.close();
      assertEquals(0, allocator.getAllocatedMemory());
      assertThrows(IllegalStateException.class, () -> vector.getInt(0));
      assertThrows(IllegalStateException.class, () -> slice.getInt(0));
    } finally {
      allocator.close();
    }
  }

  @Test
  void rowLoopsAllocateNoOwnerOrSegmentView() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(256, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), 256, state, governor, scope);
      MemoryMetrics.Snapshot before = metrics.snapshot();
      for (int i = 0; i < 256; i++) {
        vector.setLong(i, i);
      }
      long sum = 0;
      for (int i = 0; i < 256; i++) {
        sum += vector.getLong(i);
      }
      assertEquals(256L * 255 / 2, sum);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.segmentViews(), after.segmentViews());
      assertEquals(before.ownersAllocated(), after.ownersAllocated());
      assertEquals(before.arrowWrappers(), after.arrowWrappers());
      assertEquals(before.totalCopiedBytes(), after.totalCopiedBytes());
      vector.close();
    }
  }

  @Test
  void adoptBuffersTakesOwnershipOfMatchingBuffers() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      MemoryOwner data = MemoryOwner.allocate(allocator, 32, MemoryPurpose.DATA, governor, scope);
      MemoryOwner validity =
          MemoryOwner.allocate(allocator, 1, MemoryPurpose.VALIDITY, governor, scope);
      try (var dataLease = data.lease()) {
        dataLease.segment().setAtIndex(ValueLayout.JAVA_LONG, 1, 77L);
      }
      ValueVector vector =
          ValueVector.adoptBuffers(
              VectorLayout.fixedWidth(8, true), 4, state, List.of(data, validity), governor, scope);
      assertEquals(77L, vector.getLong(1));
      vector.close();
      data.close();
      validity.close();
      scope.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void adoptBuffersRejectsWrongCountsAndSizesBeforeExposure() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      MemoryOwner data = MemoryOwner.allocate(allocator, 32, MemoryPurpose.DATA, governor, scope);
      MemoryOwner validity =
          MemoryOwner.allocate(allocator, 1, MemoryPurpose.VALIDITY, governor, scope);
      MemoryOwner wrongSize =
          MemoryOwner.allocate(allocator, 16, MemoryPurpose.DATA, governor, scope);

      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  VectorLayout.fixedWidth(8, true), 4, state, List.of(data), governor, scope));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  VectorLayout.fixedWidth(8, true),
                  4,
                  state,
                  List.of(data, validity, validity),
                  governor,
                  scope));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  VectorLayout.fixedWidth(8, true),
                  4,
                  state,
                  List.of(wrongSize, validity),
                  governor,
                  scope));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  VectorLayout.fixedWidth(8, true),
                  4,
                  state,
                  Arrays.asList(data, null),
                  governor,
                  scope));

      // Nothing was leased or exposed; the buffers stay with the caller, which closes them.
      data.close();
      validity.close();
      wrongSize.close();
      scope.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void adoptBuffersRejectsMalformedUtf8OffsetsBeforeExposure() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      VectorLayout utf8 = VectorLayout.utf8();

      // First offset must be zero.
      adoptUtf8Case(allocator, governor, scope, state, utf8, new int[] {4, 8, 8, 12, 16});

      // Non-monotonic offsets are rejected.
      MemoryOwner offsetsOwner =
          MemoryOwner.allocate(allocator, 20, MemoryPurpose.OFFSET, governor, scope);
      fillOffsets(offsetsOwner, new int[] {0, 8, 4, 8, 16});
      MemoryOwner dataOwner =
          MemoryOwner.allocate(allocator, 16, MemoryPurpose.AUXILIARY, governor, scope);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  utf8, 4, state, List.of(offsetsOwner, dataOwner), governor, scope));
      // The terminal offset must stay inside the data region.
      fillOffsets(offsetsOwner, new int[] {0, 8, 8, 12, 32});
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  utf8, 4, state, List.of(offsetsOwner, dataOwner), governor, scope));
      // A valid, partially filled vector adopts with its cursor at the terminal offset.
      fillOffsets(offsetsOwner, new int[] {0, 4, 8, 16, 16});
      ValueVector vector =
          ValueVector.adoptBuffers(
              utf8, 4, state, List.of(offsetsOwner, dataOwner), governor, scope);
      assertEquals(4, vector.utf8Length(0));
      assertEquals(4, vector.utf8Length(1));
      assertEquals(8, vector.utf8Length(2));
      assertEquals(0, vector.utf8Length(3));
      AuxiliaryBuffer.Utf8Aux aux = (AuxiliaryBuffer.Utf8Aux) vector.auxiliary();
      assertEquals(16, aux.cursor());
      // Appends continue at the row whose offset equals the adopted terminal cursor.
      vector.appendUtf8(3, new byte[] {9, 9});
      assertEquals(2, vector.utf8Length(3));
      assertEquals(8, vector.utf8Length(2));
      assertEquals(18, ((AuxiliaryBuffer.Utf8Aux) vector.auxiliary()).cursor());
      vector.close();
      offsetsOwner.close();
      dataOwner.close();
      scope.close();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  private static void adoptUtf8Case(
      RootAllocator allocator,
      MemoryGovernor governor,
      MemoryScope scope,
      DataChunkState state,
      VectorLayout utf8,
      int[] offsets) {
    MemoryOwner offsetsOwner =
        MemoryOwner.allocate(allocator, 20, MemoryPurpose.OFFSET, governor, scope);
    fillOffsets(offsetsOwner, offsets);
    MemoryOwner dataOwner =
        MemoryOwner.allocate(allocator, 16, MemoryPurpose.AUXILIARY, governor, scope);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ValueVector.adoptBuffers(
                utf8, 4, state, List.of(offsetsOwner, dataOwner), governor, scope));
    offsetsOwner.close();
    dataOwner.close();
    assertEquals(0, allocator.getAllocatedMemory());
  }

  private static void fillOffsets(MemoryOwner owner, int[] offsets) {
    try (var lease = owner.lease()) {
      MemorySegment segment = lease.segment();
      for (int i = 0; i < offsets.length; i++) {
        segment.setAtIndex(ValueLayout.JAVA_INT, i, offsets[i]);
      }
    }
  }

  @Test
  void utf8VectorsAppendReadAndDistinguishEmptyFromNull() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector = ValueVector.allocate(VectorLayout.utf8(), 4, state, governor, scope);
      // A fresh UTF-8 vector needs no non-empty data allocation.
      assertEquals(0, vector.dataSnapshot().byteSize());
      vector.appendUtf8(0, "abc".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      // Multibyte UTF-8 bytes stay raw bytes (no Java String materialization).
      byte[] umlauts = "äöü".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      vector.appendUtf8(1, umlauts);
      vector.appendUtf8(2, new byte[0]);
      // The pinned utf8() layout is non-nullable: every row is valid, and an empty value is a
      // zero length, not a null.
      assertThrows(IllegalStateException.class, () -> vector.setNull(3));

      assertEquals(3, vector.utf8Length(0));
      assertEquals(umlauts.length, vector.utf8Length(1));
      assertEquals(0, vector.utf8Length(2));
      assertEquals(0, vector.utf8Offset(0));
      assertEquals(3, vector.utf8Offset(1));
      assertEquals(3 + umlauts.length, vector.utf8Offset(2));
      assertEquals(3 + umlauts.length, vector.utf8Offset(3));
      assertFalse(vector.isNull(2));
      assertFalse(vector.isNull(3));
      MemorySegment bytes = vector.utf8Bytes(1);
      assertEquals(umlauts.length, bytes.byteSize());
      for (int i = 0; i < umlauts.length; i++) {
        assertEquals(umlauts[i], bytes.get(ValueLayout.JAVA_BYTE, i));
      }
      assertEquals(0, vector.utf8Bytes(2).byteSize());
      assertThrows(IndexOutOfBoundsException.class, () -> vector.utf8Length(4));
      assertThrows(IndexOutOfBoundsException.class, () -> vector.utf8Offset(4));
      assertFalse(vector.isNull(3));

      // Offsets are monotonic across the whole capacity, so unfilled rows read as empty.
      AuxiliaryBuffer.Utf8Aux aux = (AuxiliaryBuffer.Utf8Aux) vector.auxiliary();
      assertEquals(3 + umlauts.length, aux.cursor());
      // Re-appending at an already-written row is a non-sequential append.
      assertThrows(IllegalStateException.class, () -> vector.appendUtf8(0, new byte[] {1}));
      vector.close();
      // The vector's owners return with their scope.
      scope.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void utf8GrowthIsGeometricRecordedAsResizeAndAttributedToGrowth() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector = ValueVector.allocate(VectorLayout.utf8(), 4, state, governor, scope);
      vector.appendUtf8(0, new byte[10]);
      // The empty region grows to the rounded capacity that fits the request.
      assertEquals(16, vector.dataSnapshot().byteSize());
      vector.appendUtf8(1, new byte[10]);
      vector.appendUtf8(2, new byte[10]);
      // Geometric growth (16 -> 32) is a resize; its ten carried bytes are attributed to GROW.
      assertEquals(32, vector.dataSnapshot().byteSize());
      assertEquals(2, metrics.snapshot().resizes());
      assertEquals(10, metrics.snapshot().growCopyBytes());
      vector.appendUtf8(3, new byte[10]);
      assertEquals(64, vector.dataSnapshot().byteSize());
      assertEquals(3, metrics.snapshot().resizes());
      // 10 + 30 carried bytes across the two growing resizes.
      assertEquals(40, metrics.snapshot().growCopyBytes());
      assertEquals(40, metrics.snapshot().totalCopiedBytes());
      assertEquals(0, metrics.snapshot().decodedCopyBytes());
      assertEquals(0, metrics.snapshot().interopCopyBytes());
      assertEquals(0, metrics.snapshot().spillCopyBytes());
      assertEquals(20, vector.utf8Length(0) + vector.utf8Length(3));
      vector.close();
    }
  }

  @Test
  void governorDenialDuringGrowthLeavesTheOldVectorUsable() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      // Offsets (20 bytes) plus up to 44 bytes of data fit; the next geometric step does not.
      MemoryGovernor governor = new MemoryGovernor(64, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector = ValueVector.allocate(VectorLayout.utf8(), 4, state, governor, scope);
      vector.appendUtf8(0, new byte[] {1, 2, 3, 4});
      vector.appendUtf8(1, new byte[] {5, 6, 7, 8});
      assertEquals(8, vector.utf8Length(0) + vector.utf8Length(1));
      assertThrows(IllegalStateException.class, () -> vector.appendUtf8(2, new byte[100]));
      // The previous data region is untouched and still readable.
      assertEquals(4, vector.utf8Length(0));
      assertEquals(4, vector.utf8Length(1));
      assertEquals(1, vector.utf8Bytes(0).get(ValueLayout.JAVA_BYTE, 0));
      vector.appendUtf8(2, new byte[] {9});
      assertEquals(1, vector.utf8Length(2));
      vector.close();
      scope.close();
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void resetForReuseClearsStaleLogicalState() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);

      ValueVector utf8 = ValueVector.allocate(VectorLayout.utf8(), 4, state, governor, scope);
      utf8.appendUtf8(0, "stale".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      utf8.appendUtf8(1, "also".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      utf8.setBaseAndCount(1, 2);
      utf8.resetForReuse();
      assertEquals(0, utf8.base());
      assertEquals(0, utf8.count());
      for (int i = 0; i < 4; i++) {
        assertEquals(0, utf8.utf8Length(i));
        assertFalse(utf8.isNull(i));
      }
      assertEquals(0, ((AuxiliaryBuffer.Utf8Aux) utf8.auxiliary()).cursor());
      // The next batch starts from a clean, monotonic offset state.
      utf8.appendUtf8(0, new byte[] {7});
      utf8.appendUtf8(1, new byte[] {8, 9});
      assertEquals(1, utf8.utf8Length(0));
      assertEquals(2, utf8.utf8Length(1));
      assertEquals(0, utf8.utf8Length(3));
      utf8.close();

      ValueVector nullable =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), 4, state, governor, scope);
      nullable.setInt(0, 5);
      nullable.setNull(1);
      nullable.setBaseAndCount(2, 2);
      nullable.resetForReuse();
      assertEquals(0, nullable.base());
      assertEquals(0, nullable.count());
      for (int i = 0; i < 4; i++) {
        assertFalse(nullable.isNull(i));
      }
      // All four rows valid, publication tail cleared.
      assertEquals(0x0F, nullable.validityData().get(ValueLayout.JAVA_BYTE, 0) & 0xFF);
      nullable.close();
    }
  }

  @Test
  void clearPublicationTailIsWindowAware() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(16, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), 16, state, governor, scope);
      try {
        // Whole vector at base zero: exactly the tail bits above the exposed count in the window's
        // final shared byte clear; bytes outside the published window are untouched.
        for (int i = 0; i < 5; i++) {
          vector.setLong(i, i);
        }
        vector.setBaseAndCount(0, 5);
        vector.clearPublicationTail();
        for (int i = 0; i < 5; i++) {
          assertFalse(vector.isNull(i));
        }
        for (int i = 5; i < 8; i++) {
          assertTrue(vector.isNull(i));
        }
        for (int i = 8; i < 16; i++) {
          assertFalse(vector.isNull(i), "bytes outside the published window are untouched");
        }

        // Shifted slice at base 8, count 3: the shared tail byte holds absolute rows 11..15, so
        // the repair must clear exactly those bits - not bits 3..7 of the full bitmap, which
        // would wipe the exposed rows, and not rows beyond that one shared byte.
        vector.resetForReuse();
        ValueVector slice = vector.slice(8, 3);
        try {
          assertEquals(8, slice.base());
          assertEquals(3, slice.count());
          slice.clearPublicationTail();
          for (int i = 0; i < 3; i++) {
            assertFalse(slice.isNull(i), "the exposed rows stay valid");
          }
          for (int i = 11; i < 16; i++) {
            assertTrue(vector.isNull(i), "the shared-byte tail rows clear in the parent view");
          }
          for (int i = 0; i < 11; i++) {
            assertFalse(vector.isNull(i), "rows outside the window's final byte are untouched");
          }
        } finally {
          slice.close();
        }

        // Zero and byte-aligned counts leave no shared tail bits, so the helper is a no-op.
        vector.resetForReuse();
        ValueVector empty = vector.slice(4, 0);
        ValueVector aligned = vector.slice(8, 8);
        try {
          empty.clearPublicationTail();
          aligned.clearPublicationTail();
          for (int i = 0; i < 16; i++) {
            assertFalse(vector.isNull(i));
          }
        } finally {
          empty.close();
          aligned.close();
        }

        ValueVector nonNullable =
            ValueVector.allocate(VectorLayout.fixedWidth(8, false), 16, state, governor, scope);
        try {
          assertThrows(IllegalStateException.class, nonNullable::clearPublicationTail);
        } finally {
          nonNullable.close();
        }
      } finally {
        vector.close();
      }
    }
    // The scope close released the owners; every byte must be accounted for.
    assertEquals(0, governor.metrics().snapshot().currentBytes());
  }

  @Test
  void internalIdVectorsRoundTripThroughNamedComponents() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector ids = ValueVector.allocate(VectorLayout.internalId(), 4, state, governor, scope);
      ids.setId(0, new InternalId(5, 7));
      ids.setId(3, new InternalId(Long.MAX_VALUE, -1));
      assertEquals(new InternalId(5, 7), ids.getId(0));
      assertEquals(new InternalId(Long.MAX_VALUE, -1), ids.getId(3));
      assertThrows(IllegalArgumentException.class, () -> ids.setId(0, null));

      // Named struct-of-arrays access only: writing through the named segments is visible through
      // getId, and the components are not positional child vectors.
      ids.tableIdData().setAtIndex(ValueLayout.JAVA_LONG, 1, 42);
      ids.idOffsetData().setAtIndex(ValueLayout.JAVA_LONG, 1, 43);
      assertEquals(new InternalId(42, 43), ids.getId(1));
      assertEquals(0, ids.childCount());
      assertThrows(IndexOutOfBoundsException.class, () -> ids.child(0));
      assertEquals(0, ids.view().childCount());
      assertThrows(IllegalStateException.class, ids::dataSnapshot);
      assertThrows(IllegalStateException.class, () -> ids.getInt(0));

      ids.setBaseAndCount(1, 2);
      assertEquals(new InternalId(42, 43), ids.getId(0));
      ids.close();
    }
  }

  @Test
  void nativeAosImportReadsOffsetThenTableId() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector ids = ValueVector.allocate(VectorLayout.internalId(), 4, state, governor, scope);
      // Pinned native AoS bytes: little-endian (offset, tableId) per 16-byte record.
      byte[] aos = new byte[32];
      byte[] first = new InternalId(5, 7).toNativeAos();
      byte[] second = new InternalId(-1, Long.MAX_VALUE).toNativeAos();
      System.arraycopy(first, 0, aos, 0, 16);
      System.arraycopy(second, 0, aos, 16, 16);
      // Pin the byte order explicitly: record 0 starts with the offset 7, then the table ID 5.
      assertEquals(7, aos[0]);
      assertEquals(0, aos[1]);
      assertEquals(5, aos[8]);
      assertEquals(0, aos[9]);

      try (var arena = java.lang.foreign.Arena.ofConfined()) {
        MemorySegment nativeBytes = arena.allocate(32);
        for (int i = 0; i < 16; i++) {
          nativeBytes.set(ValueLayout.JAVA_BYTE, i, aos[i]);
          nativeBytes.set(ValueLayout.JAVA_BYTE, 16 + i, aos[16 + i]);
        }
        ids.importNativeAos(nativeBytes, 2);
        assertEquals(new InternalId(5, 7), ids.getId(0));
        assertEquals(new InternalId(-1, Long.MAX_VALUE), ids.getId(1));

        assertThrows(IllegalArgumentException.class, () -> ids.importNativeAos(nativeBytes, 3));
        assertThrows(IllegalArgumentException.class, () -> ids.importNativeAos(nativeBytes, -1));
      }
      ids.close();
    }
  }

  @Test
  void wrongLayoutAccessorsAreRejected() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector ints =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 4, state, governor, scope);
      assertThrows(IllegalStateException.class, ints::offsetData);
      assertThrows(IllegalStateException.class, ints::tableIdData);
      assertThrows(IllegalStateException.class, ints::idOffsetData);
      assertThrows(IllegalStateException.class, ints::auxiliary);
      assertThrows(IllegalStateException.class, () -> ints.appendUtf8(0, new byte[1]));
      assertThrows(IllegalStateException.class, () -> ints.getId(0));
      ints.close();

      ValueVector utf8 = ValueVector.allocate(VectorLayout.utf8(), 4, state, governor, scope);
      assertThrows(IllegalStateException.class, utf8::tableIdData);
      utf8.close();
    }
  }

  @Test
  void useAfterCloseFailsDeterministically() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), 4, state, governor, scope);
      vector.close();
      vector.close();
      assertThrows(IllegalStateException.class, vector::layout);
      assertThrows(IllegalStateException.class, vector::capacity);
      assertThrows(IllegalStateException.class, vector::state);
      assertThrows(IllegalStateException.class, vector::dataPurpose);
      assertThrows(IllegalStateException.class, () -> vector.getInt(0));
      assertThrows(IllegalStateException.class, () -> vector.isNull(0));
      assertThrows(IllegalStateException.class, vector::dataSnapshot);
      assertThrows(IllegalStateException.class, vector::validityData);
      assertThrows(IllegalStateException.class, () -> vector.slice(0, 1));
      assertThrows(IllegalStateException.class, vector::resetForReuse);
      assertThrows(IllegalStateException.class, () -> vector.setBaseAndCount(0, 1));
    }
  }

  @Test
  void defaultAndNonDefaultCapacitiesEnforceTheSameBounds() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState defaultState =
          DataChunkState.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      DataChunkState customState = DataChunkState.create(4096, governor, scope);
      ValueVector defaultVector =
          ValueVector.allocate(
              VectorLayout.fixedWidth(4, false),
              Limits.DEFAULT_VECTOR_CAPACITY,
              defaultState,
              governor,
              scope);
      ValueVector customVector =
          ValueVector.allocate(
              VectorLayout.fixedWidth(4, false), 4096, customState, governor, scope);
      assertEquals(Limits.DEFAULT_VECTOR_CAPACITY, defaultVector.capacity());
      assertEquals(4096, customVector.capacity());
      defaultVector.setInt(Limits.DEFAULT_VECTOR_CAPACITY - 1, 7);
      customVector.setInt(4095, 7);
      assertEquals(7, defaultVector.getInt(Limits.DEFAULT_VECTOR_CAPACITY - 1));
      assertEquals(7, customVector.getInt(4095));
      for (ValueVector vector : new ValueVector[] {defaultVector, customVector}) {
        assertThrows(IndexOutOfBoundsException.class, () -> vector.getInt(vector.capacity()));
        assertThrows(IndexOutOfBoundsException.class, () -> vector.setInt(vector.capacity(), 1));
      }
      defaultVector.close();
      customVector.close();
    }
  }

  @Test
  void utf8SlicesReadThroughTheTranslatedBase() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector = ValueVector.allocate(VectorLayout.utf8(), 4, state, governor, scope);
      vector.appendUtf8(0, new byte[] {1, 2});
      vector.appendUtf8(1, new byte[] {3, 4, 5});
      vector.appendUtf8(2, new byte[0]);
      ValueVector slice = vector.slice(1, 2);
      assertEquals(2, slice.utf8Offset(0));
      assertEquals(5, slice.utf8Offset(1));
      assertEquals(5, vector.utf8Offset(3));
      assertEquals(3, slice.utf8Length(0));
      assertEquals(0, slice.utf8Length(1));
      assertEquals(3, slice.utf8Bytes(0).get(ValueLayout.JAVA_BYTE, 0));
      assertEquals(5, slice.utf8Bytes(0).get(ValueLayout.JAVA_BYTE, 2));
      // Appends stay exclusive to the allocating vector.
      assertThrows(IllegalStateException.class, () -> slice.appendUtf8(0, new byte[] {9}));
      vector.close();
      slice.close();
    }
  }

  @Test
  void allocationRoundingAssumptionIsPinned() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      // VectorAllocators requests the size the Arrow allocator actually hands out; if Arrow's
      // rounding granularity ever changes, owner.size() drifts from the reserved size and this
      // probe fails loudly instead of drifting the governor accounting.
      for (long logical : new long[] {1, 2, 3, 5, 12, 20, 33, 100}) {
        MemoryOwner owner =
            MemoryOwner.allocate(
                allocator,
                VectorAllocators.allocationBytes(logical),
                MemoryPurpose.SCRATCH,
                governor,
                scope);
        assertEquals(VectorAllocators.allocationBytes(logical), owner.size(), "logical " + logical);
        owner.close();
      }
      assertEquals(0, governor.metrics().snapshot().currentBytes());
    }
  }

  @Test
  void nestedAndExtensionLayoutsAreRejectedWithoutSideEffects() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryMetrics metrics = governor.metrics();
      DataChunkState state = DataChunkState.create(4, governor, scope);
      VectorLayout list = VectorLayout.unsupported("LIST");

      UnsupportedFeatureException allocateFailure =
          assertThrows(
              UnsupportedFeatureException.class,
              () -> ValueVector.allocate(list, 4, state, governor, scope));
      assertEquals("LBJ-common-nested-vectors", allocateFailure.diagnosticId());
      UnsupportedFeatureException adoptFailure =
          assertThrows(
              UnsupportedFeatureException.class,
              () -> ValueVector.adoptBuffers(list, 4, state, List.of(), governor, scope));
      assertEquals("LBJ-common-nested-vectors", adoptFailure.diagnosticId());

      // No owner, reservation, metric, or registration side effect is observable.
      MemoryMetrics.Snapshot before = metrics.snapshot();
      assertEquals(before, metrics.snapshot());
      assertEquals(0, metrics.snapshot().currentBytes());
      assertEquals(0, metrics.snapshot().reservedBytes());
      assertEquals(0, allocator.getAllocatedMemory());
      assertEquals(0, scope.registeredOwners());
      assertFalse(list.isSupported());
      assertEquals("LIST", list.unsupportedKind());

      // The direct rejection path carries the same stable diagnostic.
      UnsupportedFeatureException direct =
          assertThrows(UnsupportedFeatureException.class, () -> NestedVectors.reject("STRUCT"));
      assertEquals("LBJ-common-nested-vectors", direct.diagnosticId());
    }
  }

  @Test
  void nullableUtf8DistinguishesEmptyFromNullWithZeroLengthData() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(3, governor, scope);
      ValueVector vector = ValueVector.allocate(VectorLayout.utf8(true), 3, state, governor, scope);
      // No bytes appended: the data region stays zero-length.
      assertEquals(0, vector.dataSnapshot().byteSize());
      vector.setNonNull(0);
      vector.setNull(1);
      vector.setNonNull(2);
      // Empty string at row 0: adjacent equal offsets, validity bit set.
      assertEquals(0, vector.utf8Length(0));
      assertFalse(vector.isNull(0));
      // Null at row 1: the validity bit distinguishes it from the empty string.
      assertTrue(vector.isNull(1));
      assertFalse(vector.isNull(2));
      vector.close();
    }
  }

  @Test
  void clearPublicationTailClearsAnUnalignedBaseWithAnAlignedCount() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(16, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(1, true), 16, state, governor, scope);
      // Window [5, 13): the exposed count is byte-aligned, but the absolute window end is not,
      // so bits 13..15 share the window's last validity byte (the allocation starts all-valid)
      // and must be cleared while the exposed rows stay valid.
      vector.setBaseAndCount(5, 8);
      assertEquals((byte) 0xFF, vector.validityData().getAtIndex(ValueLayout.JAVA_BYTE, 1));
      vector.clearPublicationTail();
      // Accessors address the window relatively: exposed rows are relative 0..7 (absolute 5..12).
      for (int row = 0; row < 8; row++) {
        assertFalse(vector.isNull(row), "row " + row);
      }
      // The cleared tail bits are absolute rows 13..15, window-relative rows 8..10.
      assertTrue(vector.isNull(8));
      assertTrue(vector.isNull(9));
      assertTrue(vector.isNull(10));
      MemorySegment validity = vector.validityData();
      // Byte 1 holds absolute rows 8..15: bit 12 (exposed row 12) stays valid, bits 13..15 cleared.
      assertEquals(0x10, validity.getAtIndex(ValueLayout.JAVA_BYTE, 1) & 0xF0);
      vector.close();
      scope.close();
    }
  }

  @Test
  void importNativeAosRejectsShiftedWindowsBeyondCapacity() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.internalId(), 8, state, governor, scope);
      vector.setBaseAndCount(6, 2);
      byte[] nativeBytes = new byte[4 * InternalId.NATIVE_BYTE_WIDTH];
      // Four identifiers from base 6 would reach row 9 in a capacity-8 window; the request is
      // rejected before any write instead of failing midway on a raw segment bounds error.
      assertThrows(
          IllegalArgumentException.class,
          () -> vector.importNativeAos(MemorySegment.ofArray(nativeBytes), 4));
      vector.close();
      scope.close();
    }
  }

  @Test
  void slicesRejectResetForReuse() {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(8, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), 8, state, governor, scope);
      ValueVector slice = vector.slice(2, 4);
      try {
        // A slice shares the parent's buffers; resetting one would rewrite the parent's validity
        // and offsets. Only the allocating vector resets.
        IllegalStateException rejected =
            assertThrows(IllegalStateException.class, slice::resetForReuse);
        assertTrue(rejected.getMessage().contains("sliced vector shares its parent's buffers"));
        vector.resetForReuse();
      } finally {
        slice.close();
        vector.close();
      }
      scope.close();
    }
  }
}
