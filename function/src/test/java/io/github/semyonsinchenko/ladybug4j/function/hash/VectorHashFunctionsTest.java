package io.github.semyonsinchenko.ladybug4j.function.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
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
import io.github.semyonsinchenko.ladybug4j.function.row.KeyHashing;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class VectorHashFunctionsTest {

  private static final long SENTINEL = 0x5a5a5a5a5a5a5a5aL;
  private static final int CAPACITY = 128;

  /** The per-call constant: one key view shell, with headroom. */
  private static final long VIEW_SHELL_BYTES = 64;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("hash", ScopeRole.WORKER);
    state = DataChunkState.create(CAPACITY, governor, scope);
  }

  @AfterEach
  void tearDown() {
    state.close();
    scope.close();
  }

  @Test
  void fixedWidthAndIdHashesEqualTheSourceDerivedManifestValues() {
    List<Long> int64 = new ArrayList<>();
    List<Integer> dates = new ArrayList<>();
    List<Boolean> bools = new ArrayList<>();
    List<long[]> ids = new ArrayList<>();
    List<Long> int64Hashes = new ArrayList<>();
    List<Long> dateHashes = new ArrayList<>();
    List<Long> boolHashes = new ArrayList<>();
    List<Long> idHashes = new ArrayList<>();
    for (String[] record : ExpressionCases.records("hash")) {
      long hash = ExpressionCases.hash(record[2]);
      switch (record[0]) {
        case "INT64" -> {
          int64.add(Long.valueOf(record[1]));
          int64Hashes.add(hash);
        }
        case "DATE" -> {
          dates.add(Integer.valueOf(record[1]));
          dateHashes.add(hash);
        }
        case "BOOL" -> {
          bools.add(Boolean.valueOf(record[1]));
          boolHashes.add(hash);
        }
        case "INTERNAL_ID" -> {
          String[] parts = record[1].split(":");
          ids.add(new long[] {Long.parseUnsignedLong(parts[0]), Long.parseUnsignedLong(parts[1])});
          idHashes.add(hash);
        }
        default -> throw new AssertionError(record[0]);
      }
    }
    // A trailing null row hashes to NULL_HASH.
    int64.add(null);
    int64Hashes.add(NativeFormat.HASH_NULL);
    dates.add(null);
    dateHashes.add(NativeFormat.HASH_NULL);
    bools.add(null);
    boolHashes.add(NativeFormat.HASH_NULL);
    checkEveryForm(
        TestVectors.int64(state, governor, scope, int64.toArray(Long[]::new)), int64Hashes);
    checkEveryForm(
        TestVectors.int32(state, governor, scope, dates.toArray(Integer[]::new)), dateHashes);
    checkEveryForm(
        TestVectors.bools(state, governor, scope, bools.toArray(Boolean[]::new)), boolHashes);
    long[] tables = ids.stream().mapToLong(id -> id[0]).toArray();
    long[] offsets = ids.stream().mapToLong(id -> id[1]).toArray();
    checkEveryForm(TestVectors.ids(state, governor, scope, tables, offsets), idHashes);
  }

  @Test
  void stringHashesEqualTheStage08NativePrefixHashes() throws Exception {
    String alphabet = "abcdefghijklmnopqrstuvwxyz";
    Pattern line = Pattern.compile("\\{\"length\":(\\d+),\"hash\":(\\d+)}");
    List<String> values = new ArrayList<>();
    List<Long> hashes = new ArrayList<>();
    for (String text :
        Files.readAllLines(
            Path.of("../fixtures/native-v49/string-kernels/oracle-prefix-hashes.jsonl"))) {
      Matcher matcher = line.matcher(text);
      if (!matcher.matches()) {
        throw new AssertionError(text);
      }
      values.add(alphabet.substring(0, Integer.parseInt(matcher.group(1))));
      hashes.add(Long.parseUnsignedLong(matcher.group(2)));
    }
    assertEquals(26, values.size());
    values.add(null);
    hashes.add(NativeFormat.HASH_NULL);
    checkEveryForm(
        TestVectors.strings(state, governor, scope, values.toArray(String[]::new)), hashes);
  }

  @Test
  void multiKeyHashesCombineLeftToRightAsTheManifestRecords() {
    for (String[] record : ExpressionCases.records("combine")) {
      ValueVector left = vectorOf(record[0], record[1]);
      ValueVector right = vectorOf(record[2], record[3]);
      try (ValueVector hashes = hashVector()) {
        SelectionVector all = SelectionVector.all(0, 1);
        VectorView out = hashes.openWriteView(0, 1);
        VectorHashFunctions.computeHash(typeOf(left), left, all, out);
        VectorHashFunctions.combineHash(typeOf(right), right, all, out);
        assertEquals(ExpressionCases.hash(record[4]), out.getLong(0), String.join(" ", record));
      } finally {
        left.close();
        right.close();
      }
    }
  }

  @Test
  void unselectedStringRowsWithCorruptOffsetsAreNeverRead() {
    ValueVector keys =
        TestVectors.strings(state, governor, scope, "ab", "cd", "garbage", "gone", "xyz");
    TestVectors.corruptOffsets(keys, 2);
    for (SelectionForm form : new SelectionForm[] {SelectionForm.INDEXED, SelectionForm.BITMASK}) {
      try (ValueVector hashes = hashVector();
          SelectionVector selection =
              TestVectors.selection(form, new int[] {0, 1, 4}, 5, governor, scope)) {
        VectorView out = hashes.openWriteView(0, 5);
        VectorHashFunctions.computeHash(typeOf(keys), keys, selection, out);
        assertEquals(StringKernels.hash(bytes("xyz"), 0, 3, null), out.getLong(4));
      }
    }
    keys.close();
  }

  @Test
  void selectionPastTheKeyRowsAndBadHashViewsAreRejected() {
    ValueVector keys = TestVectors.int64(state, governor, scope, 1L, 2L);
    try (ValueVector hashes = hashVector();
        ValueVector nullableHashes =
            ValueVector.allocate(
                VectorLayout.fixedWidth(8, true), CAPACITY, state, governor, scope)) {
      VectorView out = hashes.openWriteView(0, CAPACITY);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              VectorHashFunctions.computeHash(typeOf(keys), keys, SelectionVector.all(0, 3), out));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              VectorHashFunctions.computeHash(
                  typeOf(keys),
                  keys,
                  SelectionVector.all(0, 2),
                  nullableHashes.openWriteView(0, 2)));
      // A type of another width or form, or one without a native key kernel, is rejected.
      for (PhysicalTypeId keyType :
          new PhysicalTypeId[] {
            PhysicalTypeId.INT128,
            PhysicalTypeId.INTERVAL,
            PhysicalTypeId.INT32,
            PhysicalTypeId.FLOAT,
            PhysicalTypeId.STRING
          }) {
        assertThrows(
            IllegalArgumentException.class,
            () ->
                VectorHashFunctions.computeHash(
                    KeyType.of(keyType), keys, SelectionVector.all(0, 2), out));
      }
    }
    keys.close();
  }

  @Tag("allocation")
  @Test
  @Timeout(120)
  void steadyStateHashingAllocatesOnlyTheViewShell() {
    Long[] values = new Long[CAPACITY];
    for (int i = 0; i < CAPACITY; i++) {
      values[i] = i % 7 == 0 ? null : (long) i * 31;
    }
    ValueVector keys = TestVectors.int64(state, governor, scope, values);
    ValueVector strings =
        TestVectors.strings(state, governor, scope, "a", "bb", null, "dddddddddd", "é");
    int[] odd = new int[CAPACITY / 2];
    for (int i = 0; i < odd.length; i++) {
      odd[i] = 2 * i + 1;
    }
    try (ValueVector hashes = hashVector();
        SelectionVector indexed =
            TestVectors.selection(SelectionForm.INDEXED, odd, CAPACITY, governor, scope);
        SelectionVector bitmask =
            TestVectors.selection(SelectionForm.BITMASK, odd, CAPACITY, governor, scope)) {
      VectorView out = hashes.openWriteView(0, CAPACITY);
      SelectionVector all = SelectionVector.all(0, CAPACITY);
      long before = governor.metrics().snapshot().ownersAllocated();
      for (SelectionVector selection : new SelectionVector[] {all, indexed, bitmask}) {
        AllocationBudget.assertAtMost(
            "hash and combine " + selection.form(),
            2 * VIEW_SHELL_BYTES,
            () -> {
              VectorHashFunctions.computeHash(typeOf(keys), keys, selection, out);
              VectorHashFunctions.combineHash(typeOf(keys), keys, selection, out);
            });
      }
      SelectionVector fiveRows = SelectionVector.all(0, 5);
      AllocationBudget.assertAtMost(
          "string hash",
          VIEW_SHELL_BYTES,
          () -> VectorHashFunctions.computeHash(typeOf(strings), strings, fiveRows, out));
      assertEquals(before, governor.metrics().snapshot().ownersAllocated());
    } finally {
      keys.close();
      strings.close();
    }
  }

  /**
   * Hashes {@code keys} under every selection form over all rows and over every second row, and
   * over a slice starting at row one; unselected hash rows keep the sentinel.
   */
  /**
   * Change 121: every integer width hashes as native's {@code murmurhash64} of the value widened to
   * 64 bits, sign-extended for signed types and zero-extended for unsigned ones.
   */
  @Test
  void integerWidthHashesEqualTheSourceDerivedManifestValues() {
    int checked = 0;
    for (String[] record : ExpressionCases.records("int-hash")) {
      LogicalTypeId type = LogicalTypeId.valueOf(record[0]);
      long value = new java.math.BigInteger(record[1]).longValue();
      int width = type.physicalType().width();
      ValueVector keys = TestVectors.integers(state, governor, scope, width, value);
      List<Long> expected = new ArrayList<>(List.of(ExpressionCases.hash(record[2])));
      try (ValueVector hashes = hashVector();
          SelectionVector selection =
              TestVectors.selection(SelectionForm.ALL, new int[] {0}, 1, governor, scope)) {
        VectorView out = hashes.openWriteView(0, 1);
        VectorHashFunctions.computeHash(KeyType.of(type.physicalType()), keys, selection, out);
        assertEquals(expected.getFirst(), out.getLong(0), String.join(" ", record));
      }
      keys.close();
      checked++;
    }
    assertTrue(checked >= 40, "checked " + checked);
  }

  /**
   * Change 122: a floating key equal to 0 (either sign) hashes as {@code murmurhash64(0)}, any
   * other as {@code murmurhash64} of its bits zero-extended; the fixture's {@code float-hash}
   * records are derived from the cited native formula. Change 135.17 (D2): a NaN hashes as the
   * canonical NaN, so the {@code float-hash-beyond-native} records of the non-canonical NaNs carry
   * native's raw-bits hash and the canonical NaN's hash that Ladybug4j computes.
   */
  @Test
  void floatingHashesEqualTheSourceDerivedManifestValues() {
    int checked = 0;
    for (String kind : List.of("float-hash", "float-hash-beyond-native")) {
      boolean beyond = kind.endsWith("beyond-native");
      for (String[] record : ExpressionCases.records(kind)) {
        LogicalTypeId type = LogicalTypeId.valueOf(record[0]);
        long bits = Long.parseUnsignedLong(record[1], 16);
        int width = type.physicalType().width();
        ValueVector keys = TestVectors.integers(state, governor, scope, width, bits);
        try (ValueVector hashes = hashVector();
            SelectionVector selection =
                TestVectors.selection(SelectionForm.ALL, new int[] {0}, 1, governor, scope)) {
          VectorView out = hashes.openWriteView(0, 1);
          VectorHashFunctions.computeHash(KeyType.of(type.physicalType()), keys, selection, out);
          long expected = ExpressionCases.hash(record[beyond ? 3 : 2]);
          assertEquals(expected, out.getLong(0), String.join(" ", record));
          if (beyond) {
            assertNotEquals(ExpressionCases.hash(record[2]), expected, "a real divergence");
          }
        }
        keys.close();
        checked++;
      }
    }
    assertEquals(16, checked);
  }

  /**
   * Change 123, spec scenario "Exact numeric hash values": a 128-bit key hashes both words, and a
   * decimal key as the integer of its physical width, through the vector kernel and the row hashing
   * of {@link KeyHashing}; the {@code exact-hash} records are derived from the cited native
   * formula. A {@code DECIMAL(4, 2)} -0.01 hashes as the {@code INT16} -1.
   */
  @Test
  void exactNumericHashesEqualTheSourceDerivedManifestValues() {
    int checked = 0;
    for (String[] record : ExpressionCases.records("exact-hash")) {
      java.math.BigInteger value;
      int width;
      KeyType keyType;
      java.util.regex.Matcher decimal =
          java.util.regex.Pattern.compile("DECIMAL\\((\\d+), (\\d+)\\)").matcher(record[0]);
      if (decimal.matches()) {
        int precision = Integer.parseInt(decimal.group(1));
        value =
            new java.math.BigDecimal(record[1])
                .setScale(Integer.parseInt(decimal.group(2)))
                .unscaledValue();
        width = precision <= 4 ? 2 : precision <= 9 ? 4 : precision <= 18 ? 8 : 16;
        keyType =
            switch (width) {
              case 2 -> KeyType.INT16;
              case 4 -> KeyType.INT32;
              case 8 -> KeyType.INT64;
              default -> KeyType.INT128;
            };
      } else {
        value = new java.math.BigInteger(record[1]);
        width = 16;
        keyType = KeyType.valueOf(record[0]);
      }
      ValueVector keys =
          ValueVector.allocate(
              io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(
                  width, true),
              state.capacity(),
              state,
              governor,
              scope);
      switch (width) {
        case 16 -> keys.setInt128(0, value.longValue(), value.shiftRight(64).longValue());
        case 8 -> keys.setLong(0, value.longValue());
        case 4 -> keys.setInt(0, value.intValue());
        default -> keys.setShort(0, value.shortValue());
      }
      keys.setBaseAndCount(0, 1);
      long expected = ExpressionCases.hash(record[2]);
      try (ValueVector hashes = hashVector();
          SelectionVector selection =
              TestVectors.selection(SelectionForm.ALL, new int[] {0}, 1, governor, scope)) {
        VectorView out = hashes.openWriteView(0, 1);
        VectorHashFunctions.computeHash(keyType, keys, selection, out);
        assertEquals(expected, out.getLong(0), String.join(" ", record));
      }
      assertEquals(expected, KeyHashing.hashAt(keyType, keys.view(), 0), String.join(" ", record));
      long[] rowHashes = new long[1];
      KeyHashing.hashInto(keyType, keys.view(), new int[] {0}, 1, rowHashes);
      assertEquals(expected, rowHashes[0], String.join(" ", record));
      keys.close();
      checked++;
    }
    assertEquals(22, checked);
  }

  /**
   * Change 124, spec scenario "Timestamp hash values": a timestamp key's shape selects the {@code
   * INT64} key type, and every {@code temporal-hash} record (each unit's limits, -1, 0 and
   * 1577836800) hashes as native's {@code murmurhash64} of the stored value, through the vector
   * kernel and the row hashing; each equals the hash of the same {@code INT64} key.
   */
  @Test
  void timestampHashesEqualTheNativeHashOfTheStoredInt64() {
    int checked = 0;
    for (String[] record : ExpressionCases.records("temporal-hash")) {
      io.github.semyonsinchenko.ladybug4j.common.types.LogicalType type =
          io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.of(
              LogicalTypeId.valueOf(record[0]));
      KeyType keyType = io.github.semyonsinchenko.ladybug4j.function.row.KeyShape.of(type).scalar();
      assertEquals(KeyType.INT64, keyType, record[0]);
      long value = Long.parseLong(record[1]);
      long expected = ExpressionCases.hash(record[2]);
      ValueVector keys = TestVectors.integers(state, governor, scope, Long.BYTES, value);
      try (ValueVector hashes = hashVector();
          SelectionVector selection =
              TestVectors.selection(SelectionForm.ALL, new int[] {0}, 1, governor, scope)) {
        VectorView out = hashes.openWriteView(0, 1);
        VectorHashFunctions.computeHash(keyType, keys, selection, out);
        assertEquals(expected, out.getLong(0), String.join(" ", record));
        VectorHashFunctions.computeHash(KeyType.INT64, keys, selection, out);
        assertEquals(expected, out.getLong(0), "as INT64: " + String.join(" ", record));
      }
      assertEquals(expected, KeyHashing.hashAt(keyType, keys.view(), 0), String.join(" ", record));
      keys.close();
      checked++;
    }
    assertEquals(25, checked);
    // The scenario's keys: TIMESTAMP -1, TIMESTAMP_SEC 1577836800 and TIMESTAMP_NS Long.MIN_VALUE.
    assertEquals(ExpressionCases.hash("448e29ced4103459"), hashOf(-1L));
    assertEquals(ExpressionCases.hash("a9d050d74316317d"), hashOf(1577836800L));
    assertEquals(ExpressionCases.hash("72446bbcf6c799d7"), hashOf(Long.MIN_VALUE));
  }

  private long hashOf(long value) {
    ValueVector keys = TestVectors.integers(state, governor, scope, Long.BYTES, value);
    try {
      return KeyHashing.hashAt(KeyType.INT64, keys.view(), 0);
    } finally {
      keys.close();
    }
  }

  @Test
  void signedAndUnsignedWidthsOfOneBytePatternHashApart() {
    long[] hashes = new long[2];
    int i = 0;
    for (LogicalTypeId type : List.of(LogicalTypeId.INT8, LogicalTypeId.UINT8)) {
      ValueVector keys = TestVectors.integers(state, governor, scope, 1, -1L);
      try (ValueVector out = hashVector();
          SelectionVector selection =
              TestVectors.selection(SelectionForm.ALL, new int[] {0}, 1, governor, scope)) {
        VectorView view = out.openWriteView(0, 1);
        VectorHashFunctions.computeHash(KeyType.of(type.physicalType()), keys, selection, view);
        hashes[i++] = view.getLong(0);
      }
      keys.close();
    }
    // INT8 -1 is the 64-bit -1; UINT8 255 is 0xFF.
    assertEquals(ExpressionCases.hash("448e29ced4103459"), hashes[0]);
    assertEquals(ExpressionCases.hash("b9b32f130d265d53"), hashes[1]);
    assertNotEquals(hashes[0], hashes[1]);
  }

  private void checkEveryForm(ValueVector keys, List<Long> expected) {
    int rows = expected.size();
    int[] allRows = range(0, rows);
    int[] everyOther = new int[(rows + 1) / 2];
    for (int i = 0; i < everyOther.length; i++) {
      everyOther[i] = 2 * i;
    }
    for (SelectionForm form : SelectionForm.values()) {
      check(keys, expected, 0, form, allRows);
      if (form != SelectionForm.ALL) {
        check(keys, expected, 0, form, everyOther);
      }
    }
    try (ValueVector slice = keys.slice(1, rows - 1)) {
      for (SelectionForm form : SelectionForm.values()) {
        check(slice, expected, 1, form, range(0, rows - 1));
      }
    }
    keys.close();
  }

  private void check(
      ValueVector keys, List<Long> expected, int shift, SelectionForm form, int[] positions) {
    int rows = keys.count();
    try (ValueVector hashes = hashVector();
        SelectionVector selection = TestVectors.selection(form, positions, rows, governor, scope)) {
      VectorView out = hashes.openWriteView(0, rows);
      for (int row = 0; row < rows; row++) {
        out.setLong(row, SENTINEL);
      }
      VectorHashFunctions.computeHash(typeOf(keys), keys, selection, out);
      int next = 0;
      for (int row = 0; row < rows; row++) {
        boolean selected = next < positions.length && positions[next] == row;
        long want = selected ? expected.get(row + shift) : SENTINEL;
        assertEquals(want, out.getLong(row), form + " row " + row);
        next += selected ? 1 : 0;
      }
    }
  }

  private ValueVector vectorOf(String type, String value) {
    boolean isNull = ExpressionCases.isNull(value);
    return switch (type) {
      case "INT64" ->
          TestVectors.int64(state, governor, scope, isNull ? null : Long.valueOf(value));
      case "DATE" ->
          TestVectors.int32(state, governor, scope, isNull ? null : Integer.valueOf(value));
      case "BOOL" ->
          TestVectors.bools(state, governor, scope, isNull ? null : Boolean.valueOf(value));
      default -> throw new AssertionError(type);
    };
  }

  private ValueVector hashVector() {
    return ValueVector.allocate(
        VectorLayout.fixedWidth(8, false), CAPACITY, state, governor, scope);
  }

  private static java.lang.foreign.MemorySegment bytes(String text) {
    return java.lang.foreign.MemorySegment.ofArray(
        text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  private static int[] range(int from, int to) {
    int[] out = new int[to - from];
    for (int i = 0; i < out.length; i++) {
      out[i] = from + i;
    }
    return out;
  }

  /** The key type of a test key vector, from its layout; tests build only supported keys. */
  static KeyType typeOf(ValueVector keys) {
    VectorLayout layout = keys.layout();
    return switch (ValueForm.of(layout)) {
      case BOOLEAN -> KeyType.BOOL;
      case FIXED_8 -> KeyType.INT64;
      case FIXED_4 -> KeyType.INT32;
      case UTF8 -> KeyType.STRING;
      case INTERNAL_ID -> KeyType.INTERNAL_ID;
      case FIXED_1, FIXED_2, FIXED_16, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new AssertionError(layout);
    };
  }
}
