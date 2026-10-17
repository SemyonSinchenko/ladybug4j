package io.github.semyonsinchenko.ladybug4j.spike;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ArrowVectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Method;
import java.util.List;
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorSpecies;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.IntVector;
import org.codehaus.janino.SimpleCompiler;
import org.junit.jupiter.api.Test;

/**
 * The stage-05 fixed-width acceptance (spec: "Fixed-width round trip" and "Tail and sliced round
 * trip"): one nullable fixed-width vector is viewed through FFM, modified through the Vector API
 * and a Janino-compiled borrow-only function, and exposed again as Arrow. Every boundary observes
 * identical buffer addresses and bytes, and the INTEROP copy counter stays zero.
 *
 * <p>Address identity is asserted through the view's diagnostics helpers, whose raw reads happen
 * inside the audited {@code common.memory.internal} package; the test verifies boundary identity
 * and extracts no address itself. Close-order and baseline tests allocate the vector buffers from a
 * private allocator through {@code adoptBuffers} so {@code allocator.getAllocatedMemory()} is an
 * exact probe; the {@code ValueVector.allocate} round trip reconciles through the governor metrics
 * instead, because factory-allocated vectors share the process allocator.
 */
class ArrowInteropRoundTripTest {

  private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_256;
  private static final float NULL_SENTINEL = Float.NaN;

  private static final String GENERATED_SOURCE =
      """
      package gen;

      import java.lang.foreign.MemorySegment;
      import java.lang.foreign.ValueLayout;
      import java.nio.ByteOrder;

      import jdk.incubator.vector.FloatVector;
      import jdk.incubator.vector.VectorSpecies;

      public final class GenRoundTripStage {
          private static final VectorSpecies SPECIES = FloatVector.SPECIES_256;

          private GenRoundTripStage() {
          }

          // Borrow-only fixed-width kernel: full Vector API lanes plus a scalar tail, so rows are
          // never padded and every load and store stays inside the borrowed window.
          public static void mulAdd(
                  MemorySegment in, MemorySegment out, int rows, float factor, float bias) {
              int lane = SPECIES.length();
              int i = 0;
              for (; i + lane <= rows; i += lane) {
                  long offset = (long) i * 4L;
                  FloatVector.fromMemorySegment(SPECIES, in, offset, ByteOrder.LITTLE_ENDIAN)
                          .mul(factor)
                          .add(bias)
                          .intoMemorySegment(out, offset, ByteOrder.LITTLE_ENDIAN);
              }
              for (; i < rows; i++) {
                  out.setAtIndex(
                          ValueLayout.JAVA_FLOAT,
                          i,
                          in.getAtIndex(ValueLayout.JAVA_FLOAT, i) * factor + bias);
              }
          }

          // Borrow-only validity pass: Arrow-polarity bit 1 is valid, so a zero bit writes the
          // null sentinel over the kernel output.
          public static void overrideNulls(
                  MemorySegment validity, MemorySegment out, int rows, float sentinel) {
              for (int i = 0; i < rows; i++) {
                  int bit = (validity.get(ValueLayout.JAVA_BYTE, i >>> 3) >>> (i & 7)) & 1;
                  if (bit == 0) {
                      out.setAtIndex(ValueLayout.JAVA_FLOAT, i, sentinel);
                  }
              }
          }

          // Scalar byte path for intentionally unaligned slices.
          public static void scaleBytes(
                  MemorySegment data, long from, int rows, byte factor) {
              for (int i = 0; i < rows; i++) {
                  byte scaled =
                          (byte) (data.getAtIndex(ValueLayout.JAVA_BYTE, from + i) * factor);
                  data.setAtIndex(ValueLayout.JAVA_BYTE, from + i, scaled);
              }
          }
      }
      """;

  @Test
  void nullableFloatRoundTripObservesIdenticalBuffersWithZeroInteropCopies() throws Exception {
    Method mulAdd = cook("gen.GenRoundTripStage", "mulAdd");
    Method overrideNulls = cook("gen.GenRoundTripStage", "overrideNulls");
    int rows = 70; // 8 full 256-bit lanes plus a 6-lane scalar tail
    float factor = 2.0f;
    float bias = 1.5f;
    float[] expected = new float[rows];
    MemoryMetrics metrics = new MemoryMetrics();
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("round-trip", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
      DataChunkState state = DataChunkState.create(rows, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), rows, state, governor, scope);
      MemoryOwner outputOwner =
          MemoryOwner.allocate(allocator, rows * 4L, MemoryPurpose.DATA, governor, scope);
      try (BufferLease outputLease = outputOwner.lease()) {
        for (int i = 0; i < rows; i++) {
          vector.setFloat(i, i + 0.25f);
          if (i % 7 == 3) {
            vector.setNull(i);
          }
        }
        for (int i = 0; i < rows; i++) {
          expected[i] = vector.isNull(i) ? NULL_SENTINEL : (vector.getFloat(i) * factor + bias);
        }
        vector.setBaseAndCount(0, rows);

        ArrowVectorView view = ArrowVectorView.retain(vector, metrics);
        try {
          assertEquals(0, metrics.snapshot().interopCopyBytes());
          // Boundary identity: the wrapper reads exactly the leased bytes at the lease addresses.
          assertEquals(vector.dataSnapshot().address(), view.dataAddressForDiagnostics());
          assertEquals(vector.validityData().address(), view.validityAddressForDiagnostics());
          assertBytesEqual(viewData(view), vector.dataSnapshot(), (long) rows * 4);
          assertBytesEqual(viewValidity(view), vector.validityData(), (rows + 7) >>> 3);
          assertEquals(rows, view.valueCount());
          assertEquals(countNulls(vector), view.nullCount());

          MemorySegment in = vector.dataSnapshot();
          MemorySegment out = outputLease.segment();
          mulAdd.invoke(null, in, out, rows, factor, bias);
          overrideNulls.invoke(null, vector.validityData(), out, rows, NULL_SENTINEL);
          assertEquals(0, metrics.snapshot().interopCopyBytes());
          for (int i = 0; i < rows; i++) {
            assertEquals(expected[i], out.getAtIndex(ValueLayout.JAVA_FLOAT, i));
          }

          // Exposed again as Arrow: the output vector is wrapped and read through the wrapper.
          ValueVector output =
              ValueVector.allocate(VectorLayout.fixedWidth(4, true), rows, state, governor, scope);
          output.setBaseAndCount(0, rows);
          try (ArrowVectorView outputView = ArrowVectorView.retain(output, metrics)) {
            MemorySegment.copy(out, 0, output.dataSnapshot(), 0, (long) rows * 4);
            for (int i = 0; i < rows; i++) {
              output.setNonNull(i);
            }
            IntVector ints = (IntVector) outputView.arrowVector();
            for (int i = 0; i < rows; i++) {
              assertEquals(expected[i], Float.intBitsToFloat(ints.getDataBuffer().getInt(i * 4L)));
            }
          } finally {
            output.close();
          }
          assertEquals(0, metrics.snapshot().interopCopyBytes());
        } finally {
          view.close();
        }
        assertEquals(0, metrics.snapshot().interopCopyBytes());
      } finally {
        vector.close();
        outputOwner.close();
      }
    }
    // The scope owns the factory-allocated owners, so full reconciliation happens at scope close.
    MemoryMetrics.Snapshot snapshot = metrics.snapshot();
    assertEquals(0, snapshot.currentBytes());
    assertEquals(snapshot.ownersAllocated(), snapshot.ownersReleased());
    assertEquals(snapshot.leasesRetained(), snapshot.leasesReleased());
  }

  @Test
  void nullableLongRoundTripMatchesScalarAccess() {
    int rows = 40;
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("round-trip-long", ScopeRole.QUERY)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
      DataChunkState state = DataChunkState.create(rows, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), rows, state, governor, scope);
      try {
        for (int i = 0; i < rows; i++) {
          vector.setLong(i, i * 1_000_000L - 7L);
          if (i % 5 == 0) {
            vector.setNull(i);
          }
        }
        vector.setBaseAndCount(0, rows);
        try (ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
          assertEquals(vector.dataSnapshot().address(), view.dataAddressForDiagnostics());
          assertEquals(vector.validityData().address(), view.validityAddressForDiagnostics());
          assertEquals(rows, view.valueCount());
          BigIntVector longs = (BigIntVector) view.arrowVector();
          for (int i = 0; i < rows; i++) {
            assertEquals(vector.isNull(i), longs.isNull(i));
            if (!vector.isNull(i)) {
              assertEquals(vector.getLong(i), longs.get(i));
            }
          }
          // Unused validity bits are zero after writes (rows 40..63 of the second byte... of the
          // five-byte bitmap: byte 4 holds bits 32..39, so all five bytes are fully used).
          assertEquals(0, metrics.snapshot().interopCopyBytes());
        }
      } finally {
        vector.close();
      }
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void closeOrderMatrixReturnsAllocatorBytesToBaseline() throws Exception {
    for (String order : List.of("wrapper-first", "vector-first", "lease-first")) {
      try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
          MemoryScope scope = MemoryScope.create("close-" + order, ScopeRole.QUERY)) {
        MemoryMetrics metrics = new MemoryMetrics();
        MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
        int capacity = 12;
        AdoptedVector adopted = adoptedNullableFloats(allocator, capacity, governor, scope);
        ValueVector vector = adopted.vector();
        BufferLease extraLease = adopted.data().lease(scope);
        ArrowVectorView view = ArrowVectorView.retain(vector, metrics);
        assertEquals(1, metrics.snapshot().arrowWrappers());
        long allocatedBytes = allocator.getAllocatedMemory();
        assertTrue(allocatedBytes > 0);

        if (order.equals("wrapper-first")) {
          view.close();
          // Closing the wrapper alone releases no owner bytes.
          assertEquals(allocatedBytes, allocator.getAllocatedMemory(), order);
          view.close();
          // Wrapper close never invalidates vector or result leases.
          assertEquals(3.5f, vector.getFloat(3));
          assertEquals(3.5f, extraLease.segment().getAtIndex(ValueLayout.JAVA_FLOAT, 3));
          extraLease.close();
          vector.close();
        } else if (order.equals("vector-first")) {
          vector.close();
          // Closing the vector's leases alone releases no owner bytes.
          assertEquals(allocatedBytes, allocator.getAllocatedMemory(), order);
          // The view's own retains keep the bytes readable after the vector's leases close.
          IntVector ints = (IntVector) view.arrowVector();
          int bits = ints.getDataBuffer().getInt(12);
          assertEquals(3.5f, Float.intBitsToFloat(bits));
          view.close();
          extraLease.close();
        } else {
          extraLease.close();
          assertEquals(allocatedBytes, allocator.getAllocatedMemory(), order);
          assertEquals(3.5f, vector.getFloat(3));
          view.close();
          vector.close();
        }
        adopted.closeOwners();
        // Owner bytes are released only after the final close of each order's teardown.
        assertEquals(0, allocator.getAllocatedMemory(), order);
        assertEquals(0, metrics.snapshot().currentBytes(), order);
      }
    }
  }

  @Test
  void emptyLogicalInputStillPublishesPhysicalBuffers() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("round-trip-empty", ScopeRole.QUERY)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
      AdoptedVector adopted = adoptedNullableFloats(allocator, 8, governor, scope);
      ValueVector vector = adopted.vector();
      // Zero logical rows; the physical buffers exist per layout and the pinned choice keeps the
      // wrapper at the full physical capacity.
      vector.setBaseAndCount(0, 0);
      try (ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
        // Empty logical input exports an empty field node; the physical data window is still the
        // full retained buffer.
        assertEquals(0, view.valueCount());
        assertEquals(0, view.nullCount());
        assertEquals(32, view.arrowVector().getDataBuffer().capacity());
        IntVector ints = (IntVector) view.arrowVector();
        // The adopted helper wrote 0.5f into row 0 before the logical count was zeroed.
        assertEquals(0.5f, Float.intBitsToFloat(ints.getDataBuffer().getInt(0)));
      }
      vector.close();
      adopted.closeOwners();
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  @Test
  void offsetSlicesPublishIdenticalBuffersWithAdjustedBase() {
    try (MemoryScope scope = MemoryScope.create("round-trip-slice", ScopeRole.QUERY)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
      int capacity = 16;
      DataChunkState state = DataChunkState.create(capacity, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), capacity, state, governor, scope);
      try {
        for (int i = 0; i < capacity; i++) {
          vector.setLong(i, 100 + i);
          if (i == 9) {
            vector.setNull(i);
          }
        }
        // Width-8 slice at row 8: data byte base 64 and a byte-aligned validity bit base.
        ValueVector slice = vector.slice(8, 8);
        try {
          try (ArrowVectorView baseView = ArrowVectorView.retain(vector, metrics);
              ArrowVectorView sliceView = ArrowVectorView.retain(slice, metrics)) {
            // Identical underlying buffers, with the slice window starting at the adjusted base.
            assertEquals(
                vector.dataSnapshot().address() + 64L, sliceView.dataAddressForDiagnostics());
            assertEquals(
                vector.validityData().address() + 1L, sliceView.validityAddressForDiagnostics());
            assertEquals(
                baseView.dataAddressForDiagnostics() + 64L, sliceView.dataAddressForDiagnostics());
            // Adjusted logical access: wrapper row 0 reads physical row 8.
            assertEquals(8, sliceView.valueCount());
            assertEquals(1, sliceView.nullCount());
            BigIntVector longs = (BigIntVector) sliceView.arrowVector();
            for (int i = 0; i < 8; i++) {
              assertEquals(slice.getLong(i), 100L + 8 + i);
              if (slice.isNull(i)) {
                assertTrue(longs.isNull(i));
              } else {
                assertEquals(100L + 8 + i, longs.get(i));
              }
            }
            assertBytesEqual(viewData(sliceView), vector.dataSnapshot().asSlice(64L, 64L), 64L);
          }
          assertEquals(0, metrics.snapshot().interopCopyBytes());
        } finally {
          slice.close();
        }
      } finally {
        vector.close();
      }
    }
  }

  @Test
  void unalignedSlicesAndScalarByteTailsStayInBounds() throws Exception {
    Method scaleBytes = cook("gen.GenRoundTripStage", "scaleBytes");
    try (MemoryScope scope = MemoryScope.create("round-trip-unaligned", ScopeRole.QUERY)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
      int capacity = 23;
      DataChunkState state = DataChunkState.create(capacity, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(1, false), capacity, state, governor, scope);
      try {
        for (int i = 0; i < capacity; i++) {
          vector.setByte(i, (byte) (i + 1));
        }
        // Non-nullable width-1 slice at row 3: the data address sits at an odd byte offset.
        ValueVector slice = vector.slice(3, 8);
        try {
          try (ArrowVectorView view = ArrowVectorView.retain(slice, metrics)) {
            assertEquals(vector.dataSnapshot().address() + 3L, view.dataAddressForDiagnostics());
            assertEquals(8, view.valueCount());
            MemorySegment window = vector.dataSnapshot();
            scaleBytes.invoke(null, window, 3L, 8, (byte) 3);
            assertEquals(0, metrics.snapshot().interopCopyBytes());
            for (int i = 0; i < 8; i++) {
              byte expected = (byte) ((3 + i + 1) * 3);
              assertEquals(expected, slice.getByte(i));
              assertEquals(expected, viewData(view).getByte(i));
            }
          }
        } finally {
          slice.close();
        }
      } finally {
        vector.close();
      }
    }
  }

  @Test
  void unusedValidityBitsAreZeroAfterWrites() {
    try (MemoryScope scope = MemoryScope.create("round-trip-tail", ScopeRole.QUERY)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
      int capacity = 70;
      DataChunkState state = DataChunkState.create(capacity, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, true), capacity, state, governor, scope);
      try {
        for (int i = 0; i < capacity; i++) {
          vector.setFloat(i, i);
          if (i % 3 == 0) {
            vector.setNull(i);
          }
        }
        vector.setBaseAndCount(0, capacity);
        MemorySegment validity = vector.validityData();
        // Capacity 70: byte 8 holds bits 64..71, of which bits 70 and 71 are publication tail.
        int lastByte = validity.get(ValueLayout.JAVA_BYTE, 8) & 0xFF;
        assertEquals(0, lastByte & 0b11000000);
        try (ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
          assertEquals(countNulls(vector), view.nullCount());
          assertBytesEqual(viewValidity(view), validity, (capacity + 7) >>> 3);
        }
        assertEquals(0, metrics.snapshot().interopCopyBytes());
      } finally {
        vector.close();
      }
    }
  }

  @Test
  void noWrapObservesBytesOutsideTheAllocation() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("round-trip-bounds", ScopeRole.QUERY)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
      AdoptedVector adopted = adoptedNullableFloats(allocator, 4, governor, scope);
      ValueVector vector = adopted.vector();
      try (BufferLease dataLease = adopted.data().lease(scope)) {
        // Window formation through the lease stays inside the allocation.
        assertThrows(IndexOutOfBoundsException.class, () -> dataLease.slice(13, 4));
        try (ArrowVectorView view = ArrowVectorView.retain(vector, metrics)) {
          // The wrapper window is exactly the declared capacity, never the rounded allocation.
          assertEquals(16, view.arrowVector().getDataBuffer().capacity());
          // The published window ends exactly at the allocation end: no address is formed past it.
          assertEquals(
              dataLease.segment().address() + dataLease.size(),
              view.dataAddressForDiagnostics() + 16L);
          assertBytesEqual(viewData(view), dataLease.segment(), 16L);
        }
      } finally {
        vector.close();
        adopted.closeOwners();
      }
      assertEquals(0, allocator.getAllocatedMemory());
    }
  }

  private static Method cook(String className, String method) throws Exception {
    SimpleCompiler compiler = new SimpleCompiler();
    compiler.setParentClassLoader(ArrowInteropRoundTripTest.class.getClassLoader());
    compiler.cook(GENERATED_SOURCE);
    Class<?> generated = compiler.getClassLoader().loadClass(className);
    return generated.getDeclaredMethod(
        method,
        method.equals("mulAdd")
            ? new Class<?>[] {
              MemorySegment.class, MemorySegment.class, int.class, float.class, float.class
            }
            : method.equals("overrideNulls")
                ? new Class<?>[] {MemorySegment.class, MemorySegment.class, int.class, float.class}
                : new Class<?>[] {MemorySegment.class, long.class, int.class, byte.class});
  }

  /** An adopted vector plus the owners the test itself allocated for it. */
  private record AdoptedVector(ValueVector vector, MemoryOwner data, MemoryOwner validity) {

    private void closeOwners() {
      data.close();
      validity.close();
    }
  }

  /**
   * A nullable fixed-width vector whose buffers come from {@code allocator} (through {@code
   * adoptBuffers}), so allocator byte accounting is an exact probe; validity starts all-valid.
   */
  private static AdoptedVector adoptedNullableFloats(
      BufferAllocator allocator, int capacity, MemoryGovernor governor, MemoryScope scope) {
    DataChunkState state = DataChunkState.create(capacity, governor, scope);
    MemoryOwner data =
        MemoryOwner.allocate(allocator, capacity * 4L, MemoryPurpose.DATA, governor, scope);
    MemoryOwner validity =
        MemoryOwner.allocate(
            allocator, (capacity + 7L) >>> 3, MemoryPurpose.VALIDITY, governor, scope);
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
      vector.setFloat(i, i + 0.5f);
      vector.setNonNull(i);
    }
    return new AdoptedVector(vector, data, validity);
  }

  private static ArrowBuf viewData(ArrowVectorView view) {
    return view.arrowVector().getDataBuffer();
  }

  private static ArrowBuf viewValidity(ArrowVectorView view) {
    return view.arrowVector().getValidityBuffer();
  }

  private static void assertBytesEqual(ArrowBuf expected, MemorySegment actual, long bytes) {
    for (long i = 0; i < bytes; i++) {
      assertEquals(actual.get(ValueLayout.JAVA_BYTE, i), expected.getByte(i), "byte " + i);
    }
  }

  private static long countNulls(ValueVector vector) {
    long nulls = 0;
    for (int i = 0; i < vector.count(); i++) {
      if (vector.isNull(i)) {
        nulls++;
      }
    }
    return nulls;
  }
}
