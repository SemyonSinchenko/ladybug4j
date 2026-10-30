package io.github.semyonsinchenko.ladybug4j.function.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The one key hash: values derived by hand from the pinned {@code hash_functions.h} for the types
 * the native hash records lack, and the vector kernels agreeing with {@link KeyHash} row by row for
 * every execution type, selection form, and null pattern.
 */
class KeyHashTest {

  /** The physical types execution can hold, which the hash table accepts as keys. */
  static final PhysicalTypeId[] KEY_TYPES = {
    PhysicalTypeId.BOOL,
    PhysicalTypeId.INT8,
    PhysicalTypeId.INT16,
    PhysicalTypeId.INT32,
    PhysicalTypeId.INT64,
    PhysicalTypeId.UINT8,
    PhysicalTypeId.UINT16,
    PhysicalTypeId.UINT32,
    PhysicalTypeId.UINT64,
    PhysicalTypeId.FLOAT,
    PhysicalTypeId.DOUBLE,
    PhysicalTypeId.STRING,
    PhysicalTypeId.INTERNAL_ID
  };

  private static final int CAPACITY = 256;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("key-hash", ScopeRole.WORKER);
    state = DataChunkState.create(CAPACITY, governor, scope);
  }

  @AfterEach
  void tearDown() {
    state.close();
    scope.close();
  }

  /**
   * {@code murmurhash64} computed by hand from its five steps for each input; the casts follow the
   * C++ implicit conversion to {@code uint64_t}: signed widths sign-extend, unsigned widths and the
   * {@code float} bit pattern zero-extend.
   */
  @Test
  void hashesEqualValuesDerivedFromThePinnedHashFunctions() {
    long minusOne = 0x448e29ced4103459L;
    assertEquals(0, KeyHash.murmur64(0));
    assertEquals(0x4179b061e0c0e0d0L, KeyHash.ofBool(true));
    assertEquals(0, KeyHash.ofBool(false));
    // INT8 -1, INT16 -1, INT32 -1, and INT64 -1 all widen to 0xFFFF_FFFF_FFFF_FFFF.
    assertEquals(minusOne, KeyHash.ofSigned((byte) -1));
    assertEquals(minusOne, KeyHash.ofSigned((short) -1));
    assertEquals(minusOne, KeyHash.ofSigned(-1));
    assertEquals(minusOne, KeyHash.ofSigned(-1L));
    assertEquals(0xb1f5682a49918b94L, KeyHash.ofSigned((byte) -128));
    // UINT8 255, UINT16 65535, and UINT32 2^32 - 1 zero-extend.
    assertEquals(0xb9b32f130d265d53L, KeyHash.ofUnsigned(Byte.toUnsignedLong((byte) -1)));
    assertEquals(0xc241494e82d49587L, KeyHash.ofUnsigned(Byte.toUnsignedLong((byte) -128)));
    assertEquals(0xbc359294703682b0L, KeyHash.ofUnsigned(Short.toUnsignedLong((short) -1)));
    assertEquals(0x41c6aec41b1456d1L, KeyHash.ofUnsigned(Integer.toUnsignedLong(-1)));
    assertEquals(minusOne, KeyHash.ofUnsigned(-1L), "UINT64 2^64 - 1 is all ones");
    // DOUBLE and FLOAT: zero of either sign is murmurhash64(0), every other value its raw bits.
    assertEquals(0, KeyHash.ofDouble(0.0));
    assertEquals(0, KeyHash.ofDouble(-0.0));
    assertEquals(0x17af14cfd2582833L, KeyHash.ofDouble(1.5));
    assertEquals(0x7d351e8984c7f4e3L, KeyHash.ofDouble(-2.0));
    assertEquals(
        0x7f45b3e5de93871eL, KeyHash.ofDouble(Double.longBitsToDouble(0x7ff8000000000000L)));
    assertEquals(0, KeyHash.ofFloat(0.0f));
    assertEquals(0, KeyHash.ofFloat(-0.0f));
    assertEquals(0x0c2ce0d716edeca8L, KeyHash.ofFloat(1.5f));
    assertEquals(0x54e9ad955a18bd68L, KeyHash.ofFloat(-1.0f), "the sign bit is not extended");
    assertEquals(0x81b9490e94094d70L, KeyHash.ofFloat(Float.intBitsToFloat(0x7fc00000)));
    assertEquals(
        KeyHash.murmur64(7) ^ KeyHash.murmur64(3), KeyHash.ofInternalId(3, 7), "mm(off)^mm(tab)");
    assertEquals(-1L, KeyHash.NULL);
    assertEquals(0xbf58476d1ce4e5b9L * 5 ^ 9, KeyHash.combine(5, 9));
  }

  @Test
  void signedZeroAndNaNFollowIeeeEquality() {
    assertTrue(KeyEquality.ofDouble(-0.0, 0.0));
    assertTrue(KeyEquality.ofFloat(-0.0f, 0.0f));
    assertFalse(KeyEquality.ofDouble(Double.NaN, Double.NaN));
    assertFalse(KeyEquality.ofFloat(Float.NaN, Float.NaN));
    assertTrue(KeyEquality.ofInternalId(1, 2, 1, 2));
    assertFalse(KeyEquality.ofInternalId(1, 2, 2, 1));
  }

  @Test
  void theKernelsHashEveryTypeLikeTheScalarDefinition() {
    SplittableRandom random = new SplittableRandom(36);
    int rows = 150;
    int[] all = range(0, rows);
    List<Integer> sparse = new ArrayList<>();
    for (int row = 0; row < rows; row++) {
      if (random.nextInt(3) == 0) {
        sparse.add(row);
      }
    }
    int[] some = sparse.stream().mapToInt(Integer::intValue).toArray();
    for (PhysicalTypeId type : KEY_TYPES) {
      for (boolean withNulls : new boolean[] {false, true}) {
        ValueVector keys = randomKeys(type, rows, withNulls, random);
        ValueVector second = randomKeys(type, rows, withNulls, random);
        try {
          for (SelectionForm form : SelectionForm.values()) {
            check(type, keys, second, form, all);
            if (form != SelectionForm.ALL) {
              check(type, keys, second, form, some);
            }
          }
        } finally {
          keys.close();
          second.close();
        }
      }
    }
  }

  private void check(
      PhysicalTypeId type, ValueVector keys, ValueVector second, SelectionForm form, int[] rows) {
    try (ValueVector hashes =
            ValueVector.allocate(
                VectorLayout.fixedWidth(8, false), CAPACITY, state, governor, scope);
        SelectionVector selection =
            TestVectors.selection(form, rows, keys.count(), governor, scope)) {
      VectorView out = hashes.openWriteView(0, keys.count());
      VectorHashFunctions.computeHash(type, keys, selection, out);
      for (int row : rows) {
        assertEquals(scalarHash(type, keys.view(), row), out.getLong(row), type + " " + form);
      }
      VectorHashFunctions.combineHash(type, second, selection, out);
      for (int row : rows) {
        long expected =
            KeyHash.combine(
                scalarHash(type, keys.view(), row), scalarHash(type, second.view(), row));
        assertEquals(expected, out.getLong(row), type + " combined " + form);
      }
    }
  }

  @Test
  @Timeout(120)
  void everyTypeHashesWithoutPerRowAllocation() {
    SplittableRandom random = new SplittableRandom(7);
    for (PhysicalTypeId type : KEY_TYPES) {
      ValueVector keys = randomKeys(type, CAPACITY, true, random);
      try (ValueVector hashes =
              ValueVector.allocate(
                  VectorLayout.fixedWidth(8, false), CAPACITY, state, governor, scope);
          SelectionVector indexed =
              TestVectors.selection(
                  SelectionForm.INDEXED, range(0, CAPACITY / 2), CAPACITY, governor, scope)) {
        VectorView out = hashes.openWriteView(0, CAPACITY);
        SelectionVector all = SelectionVector.all(0, CAPACITY);
        long owners = governor.metrics().snapshot().ownersAllocated();
        for (SelectionVector selection : new SelectionVector[] {all, indexed}) {
          // Two calls over 256 rows: the view shells only, never a per-row object.
          AllocationBudget.assertAtMost(
              type + " hash and combine " + selection.form(),
              128,
              () -> {
                VectorHashFunctions.computeHash(type, keys, selection, out);
                VectorHashFunctions.combineHash(type, keys, selection, out);
              });
        }
        assertEquals(owners, governor.metrics().snapshot().ownersAllocated());
      } finally {
        keys.close();
      }
    }
  }

  /** The scalar hash of one row, read through the view and hashed through {@link KeyHash}. */
  static long scalarHash(PhysicalTypeId type, VectorView view, int row) {
    if (view.mayHaveNulls() && !view.isValid(row)) {
      return KeyHash.NULL;
    }
    return switch (type) {
      case BOOL -> KeyHash.ofBool(view.getBoolean(row));
      case INT8 -> KeyHash.ofSigned(view.getByte(row));
      case INT16 -> KeyHash.ofSigned(view.getShort(row));
      case INT32 -> KeyHash.ofSigned(view.getInt(row));
      case INT64 -> KeyHash.ofSigned(view.getLong(row));
      case UINT8 -> KeyHash.ofUnsigned(Byte.toUnsignedLong(view.getByte(row)));
      case UINT16 -> KeyHash.ofUnsigned(Short.toUnsignedLong(view.getShort(row)));
      case UINT32 -> KeyHash.ofUnsigned(Integer.toUnsignedLong(view.getInt(row)));
      case UINT64 -> KeyHash.ofUnsigned(view.getLong(row));
      case FLOAT -> KeyHash.ofFloat(view.getFloat(row));
      case DOUBLE -> KeyHash.ofDouble(view.getDouble(row));
      case STRING -> {
        long start = view.utf8Start(row);
        yield KeyHash.ofString(view.data(), start, (int) (view.utf8End(row) - start));
      }
      case INTERNAL_ID -> KeyHash.ofInternalId(view.tableIdAt(row), view.offsetAt(row));
      default -> throw new AssertionError(type);
    };
  }

  /**
   * A vector of {@code rows} random values of {@code type}, a quarter null when {@code withNulls}.
   * Values come from a small domain so equal values recur, and include zero of both signs and NaN
   * for floating point.
   */
  ValueVector randomKeys(
      PhysicalTypeId type, int rows, boolean withNulls, SplittableRandom random) {
    return randomKeys(type, rows, withNulls, random, state, governor, scope);
  }

  static ValueVector randomKeys(
      PhysicalTypeId type,
      int rows,
      boolean withNulls,
      SplittableRandom random,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope) {
    if (type == PhysicalTypeId.STRING) {
      String[] values = new String[rows];
      for (int row = 0; row < rows; row++) {
        values[row] =
            withNulls && random.nextInt(4) == 0
                ? null
                : "key-".repeat(random.nextInt(4)) + random.nextInt(3);
      }
      return TestVectors.strings(state, governor, scope, values);
    }
    VectorLayout layout =
        type == PhysicalTypeId.INTERNAL_ID
            ? VectorLayout.internalId(true)
            : VectorLayout.forPhysicalType(type);
    ValueVector vector = ValueVector.allocate(layout, state.capacity(), state, governor, scope);
    vector.setBaseAndCount(0, rows);
    VectorView view = vector.openWriteView(0, rows);
    for (int row = 0; row < rows; row++) {
      long value = random.nextInt(7) - 3;
      if (random.nextInt(5) == 0) {
        value = random.nextLong();
      }
      switch (type) {
        case BOOL -> view.setBoolean(row, (value & 1) == 0);
        case INT8, UINT8 -> view.setByte(row, (byte) value);
        case INT16, UINT16 -> view.setShort(row, (short) value);
        case INT32, UINT32 -> view.setInt(row, (int) value);
        case INT64, UINT64 -> view.setLong(row, value);
        case FLOAT -> view.setFloat(row, floatOf(value));
        case DOUBLE -> view.setDouble(row, doubleOf(value));
        case INTERNAL_ID -> view.setId(row, value & 1, value & 0xF);
        default -> throw new AssertionError(type);
      }
      if (layout.nullable()) {
        if (withNulls && random.nextInt(4) == 0) {
          view.setNull(row);
        } else {
          view.setValid(row);
        }
      }
    }
    return vector;
  }

  private static float floatOf(long value) {
    return switch ((int) value) {
      case -3 -> -0.0f;
      case -2 -> Float.NaN;
      default -> value;
    };
  }

  private static double doubleOf(long value) {
    return switch ((int) value) {
      case -3 -> -0.0;
      case -2 -> Double.NaN;
      default -> value;
    };
  }

  static MemorySegment bytes(String text) {
    return MemorySegment.ofArray(text.getBytes(StandardCharsets.UTF_8));
  }

  static int[] range(int from, int to) {
    int[] out = new int[to - from];
    for (int i = 0; i < out.length; i++) {
      out[i] = from + i;
    }
    return out;
  }
}
