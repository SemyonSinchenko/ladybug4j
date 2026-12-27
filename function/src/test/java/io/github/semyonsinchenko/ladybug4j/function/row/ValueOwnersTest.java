package io.github.semyonsinchenko.ladybug4j.function.row;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Every value-form owner round-trips its form through store, load, range copy and gather, over
 * every selection form, with nulls and empty strings, on a sliced output view and a row count that
 * is not a multiple of 64.
 */
class ValueOwnersTest {

  private static final int CAPACITY = 128;
  private static final int ROWS = 67;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("value-owners", ScopeRole.WORKER);
    state = DataChunkState.create(CAPACITY, governor, scope);
  }

  @AfterEach
  void tearDown() {
    state.close();
    scope.close();
  }

  @Test
  void everyFixedWidthRoundTrips() {
    for (int width : new int[] {1, 2, 4, 8, 16}) {
      ValueForm form = ValueForm.of(VectorLayout.fixedWidth(width, true));
      try (ValueVector source = fixedVector(width, form)) {
        VectorView src = source.view();
        for (SelectionForm selectionForm : SelectionForm.values()) {
          int[] positions = positions(selectionForm);
          int count = positions.length;
          try (Arena arena = Arena.ofConfined()) {
            MemorySegment values = arena.allocate((long) width * count, 8);
            MemorySegment validity = validity(arena, src, positions, count);
            FixedWidthValues.append(form, src, positions, count, values, 0);
            for (int i = 0; i < count; i++) {
              assertLoaded(form, src, values, positions[i], i);
            }
            try (ValueVector out = allocate(VectorLayout.fixedWidth(width, true))) {
              out.setBaseAndCount(1, count);
              FixedWidthValues.copyRange(form, values, validity, 0, count, out);
              assertFixedValues(form, out.view(), src, positions, count);
            }
            try (ValueVector out = allocate(VectorLayout.fixedWidth(width, true))) {
              long[] rows = reversed(range(count), count);
              FixedWidthValues.gather(form, values, validity, rows, 0, count, out, 1);
              VectorView gathered = out.view();
              for (int i = 0; i < count; i++) {
                assertValueEquals(form, src, positions[(int) rows[i]], gathered, i + 1);
              }
            }
          }
        }
      }
    }
  }

  @Test
  void booleanRoundTripsPackedAndByte() {
    for (SelectionForm selectionForm : SelectionForm.values()) {
      int[] positions = positions(selectionForm);
      int count = positions.length;
      try (ValueVector source = boolVector()) {
        VectorView src = source.view();
        try (Arena arena = Arena.ofConfined()) {
          MemorySegment packed = arena.allocate(((long) count + 63) / 64 * 8, 8);
          MemorySegment bytes = arena.allocate(count, 1);
          MemorySegment validity = validity(arena, src, positions, count);
          BooleanValues.append(true, src, positions, count, packed, 0);
          BooleanValues.append(false, src, positions, count, bytes, 0);
          for (int i = 0; i < count; i++) {
            assertEquals(src.getBoolean(positions[i]), BooleanValues.at(true, packed, i));
            assertEquals(src.getBoolean(positions[i]), BooleanValues.at(false, bytes, i));
          }
          try (ValueVector out = allocate(VectorLayout.booleanLayout(true))) {
            out.setBaseAndCount(1, count);
            BooleanValues.copyRange(true, packed, validity, 0, count, out);
            assertBooleans(out.view(), src, positions, count);
          }
          try (ValueVector out = allocate(VectorLayout.booleanLayout(true))) {
            long[] rows = reversed(range(count), count);
            BooleanValues.gather(true, packed, validity, rows, 0, count, out, 1);
            for (int i = 0; i < count; i++) {
              VectorView gathered = out.view();
              assertEquals(src.getBoolean(positions[(int) rows[i]]), gathered.getBoolean(i + 1));
            }
          }
          try (ValueVector out = allocate(VectorLayout.booleanLayout(true))) {
            BooleanValues.copyRange(false, bytes, validity, 0, count, out);
            assertBooleans(out.view(), src, positions, count);
          }
        }
      }
    }
  }

  @Test
  void utf8RoundTripsWithEmptyAndLongStrings() {
    for (SelectionForm selectionForm : SelectionForm.values()) {
      int[] positions = positions(selectionForm);
      int count = positions.length;
      try (ValueVector source = stringVector()) {
        VectorView src = source.view();
        long total = Utf8Values.byteCount(src, positions, count);
        try (Arena arena = Arena.ofConfined()) {
          MemorySegment bytes = arena.allocate(Math.max(1, total), 1);
          MemorySegment ends = arena.allocate(((long) count + 1) * 8, 8);
          MemorySegment validity = validity(arena, src, positions, count);
          long cursor = Utf8Values.append(src, positions, count, bytes, ends, 0, 0);
          assertEquals(total, cursor);
          for (int i = 0; i < count; i++) {
            int row = positions[i];
            long start = Utf8Values.start(ends, i);
            assertEquals(src.utf8End(row) - src.utf8Start(row), Utf8Values.length(ends, i));
            assertArrayEquals(bytes(src, row), bytes(bytes, start, Utf8Values.length(ends, i)));
          }
          try (ValueVector out = allocate(VectorLayout.utf8(true))) {
            Utf8Values.copyRange(bytes, ends, validity, 0, count, out);
            assertStrings(out.view(), src, positions, count);
          }
          try (ValueVector out = allocate(VectorLayout.utf8(true))) {
            long[] rows = reversed(range(count), count);
            Utf8Values.gather(bytes, ends, validity, rows, 0, count, out, 1);
            VectorView gathered = out.view();
            for (int i = 0; i < count; i++) {
              int row = positions[(int) rows[i]];
              assertArrayEquals(bytes(src, row), bytes(gathered, i + 1));
            }
          }
        }
      }
    }
  }

  @Test
  void internalIdRoundTrips() {
    for (SelectionForm selectionForm : SelectionForm.values()) {
      int[] positions = positions(selectionForm);
      int count = positions.length;
      try (ValueVector source = idVector()) {
        VectorView src = source.view();
        try (Arena arena = Arena.ofConfined()) {
          MemorySegment tables = arena.allocate((long) count * 8, 8);
          MemorySegment offsets = arena.allocate((long) count * 8, 8);
          MemorySegment validity = validity(arena, src, positions, count);
          InternalIdValues.append(src, positions, count, tables, offsets, 0);
          for (int i = 0; i < count; i++) {
            assertEquals(src.tableIdAt(positions[i]), InternalIdValues.tableIdAt(tables, i));
            assertEquals(src.offsetAt(positions[i]), InternalIdValues.offsetAt(offsets, i));
          }
          try (ValueVector out = allocate(VectorLayout.internalId(true))) {
            out.setBaseAndCount(1, count);
            InternalIdValues.copyRange(tables, offsets, validity, 0, count, out);
            VectorView copied = out.view();
            for (int i = 0; i < count; i++) {
              assertEquals(src.tableIdAt(positions[i]), copied.tableIdAt(i));
              assertEquals(src.offsetAt(positions[i]), copied.offsetAt(i));
            }
          }
          try (ValueVector out = allocate(VectorLayout.internalId(true))) {
            long[] rows = reversed(range(count), count);
            InternalIdValues.gather(tables, offsets, validity, rows, 0, count, out, 1);
            VectorView gathered = out.view();
            for (int i = 0; i < count; i++) {
              assertEquals(src.tableIdAt(positions[(int) rows[i]]), gathered.tableIdAt(i + 1));
              assertEquals(src.offsetAt(positions[(int) rows[i]]), gathered.offsetAt(i + 1));
            }
          }
        }
      }
    }
  }

  private void assertLoaded(
      ValueForm form, VectorView src, MemorySegment values, int row, int storedRow) {
    switch (form) {
      case FIXED_16 -> {
        assertEquals(src.int128Low(row), FixedWidthValues.int128LowAt(values, storedRow));
        assertEquals(src.int128High(row), FixedWidthValues.int128HighAt(values, storedRow));
      }
      case FIXED_8 ->
          assertEquals(src.getLong(row), FixedWidthValues.longValueAt(values, storedRow));
      case FIXED_4 -> assertEquals(src.getInt(row), FixedWidthValues.intAt(values, storedRow));
      case FIXED_2 -> assertEquals(src.getShort(row), FixedWidthValues.shortAt(values, storedRow));
      case FIXED_1 -> assertEquals(src.getByte(row), FixedWidthValues.byteAt(values, storedRow));
      default -> throw new AssertionError(form);
    }
  }

  private static void assertValueEquals(
      ValueForm form, VectorView source, int row, VectorView out, int outRow) {
    switch (form) {
      case FIXED_16 -> {
        assertEquals(source.int128Low(row), out.int128Low(outRow));
        assertEquals(source.int128High(row), out.int128High(outRow));
      }
      case FIXED_8 -> assertEquals(source.getLong(row), out.getLong(outRow));
      case FIXED_4 -> assertEquals(source.getInt(row), out.getInt(outRow));
      case FIXED_2 -> assertEquals(source.getShort(row), out.getShort(outRow));
      case FIXED_1 -> assertEquals(source.getByte(row), out.getByte(outRow));
      default -> throw new AssertionError(form);
    }
  }

  private static void assertFixedValues(
      ValueForm form, VectorView out, VectorView source, int[] positions, int count) {
    for (int i = 0; i < count; i++) {
      assertValueEquals(form, source, positions[i], out, i);
    }
  }

  private static void assertBooleans(
      VectorView out, VectorView source, int[] positions, int count) {
    for (int i = 0; i < count; i++) {
      assertEquals(source.getBoolean(positions[i]), out.getBoolean(i));
    }
  }

  private static void assertStrings(VectorView out, VectorView source, int[] positions, int count) {
    for (int i = 0; i < count; i++) {
      assertArrayEquals(bytes(source, positions[i]), bytes(out, i));
    }
  }

  private int[] positions(SelectionForm form) {
    int[] candidates =
        switch (form) {
          case ALL -> range(ROWS);
          case INDEXED -> everyOther(ROWS);
          case BITMASK -> everyThird(ROWS);
        };
    try (SelectionVector selection =
        TestVectors.selection(form, candidates, ROWS, governor, scope)) {
      return TestVectors.positions(selection);
    }
  }

  private ValueVector fixedVector(int width, ValueForm form) {
    ValueVector vector = allocate(VectorLayout.fixedWidth(width, true));
    for (int row = 0; row < ROWS; row++) {
      if (row % 9 == 4) {
        vector.setNull(row);
        continue;
      }
      switch (form) {
        case FIXED_1 -> vector.setByte(row, (byte) (row * 3 - 70));
        case FIXED_2 -> vector.setShort(row, (short) (row * 31 - 700));
        case FIXED_4 -> vector.setInt(row, row * 100_003 - 3_000_000);
        case FIXED_8 -> vector.setLong(row, row * 1_000_000_007L - 7);
        case FIXED_16 -> vector.setInt128(row, row * 13L - 5, -row * 17L + 3);
        default -> throw new AssertionError(form);
      }
    }
    vector.setBaseAndCount(0, ROWS);
    return vector;
  }

  private ValueVector boolVector() {
    ValueVector vector = allocate(VectorLayout.booleanLayout(true));
    for (int row = 0; row < ROWS; row++) {
      if (row % 9 == 4) {
        vector.setNull(row);
      } else {
        vector.setBoolean(row, row % 3 == 0);
      }
    }
    vector.setBaseAndCount(0, ROWS);
    return vector;
  }

  private ValueVector stringVector() {
    ValueVector vector = allocate(VectorLayout.utf8(true));
    for (int row = 0; row < ROWS; row++) {
      if (row % 9 == 4) {
        vector.appendUtf8(row, new byte[0]);
        vector.setNull(row);
      } else {
        vector.appendUtf8(
            row, ("v" + row + ":" + "x".repeat(row % 20)).getBytes(StandardCharsets.UTF_8));
      }
    }
    vector.setBaseAndCount(0, ROWS);
    return vector;
  }

  private ValueVector idVector() {
    ValueVector vector = allocate(VectorLayout.internalId(true));
    for (int row = 0; row < ROWS; row++) {
      if (row % 9 == 4) {
        vector.setNull(row);
      } else {
        vector.setId(row, new InternalId(row % 3, row * 7L + 1));
      }
    }
    vector.setBaseAndCount(0, ROWS);
    return vector;
  }

  private ValueVector allocate(VectorLayout layout) {
    return ValueVector.allocate(layout, CAPACITY, state, governor, scope);
  }

  private static MemorySegment validity(
      Arena arena, VectorView source, int[] positions, int count) {
    MemorySegment validity = arena.allocate(((long) count + 63) / 64 * 8, 8);
    for (int i = 0; i < count; i++) {
      if (source.isValid(positions[i])) {
        Validity.setValid(validity, i);
      }
    }
    return validity;
  }

  private static byte[] bytes(VectorView view, int row) {
    long start = view.utf8Start(row);
    long end = view.utf8End(row);
    return view.data().asSlice(start, end - start).toArray(ValueLayout.JAVA_BYTE);
  }

  private static byte[] bytes(MemorySegment data, long start, long length) {
    return data.asSlice(start, length).toArray(ValueLayout.JAVA_BYTE);
  }

  private static int[] range(int count) {
    int[] out = new int[count];
    for (int i = 0; i < count; i++) {
      out[i] = i;
    }
    return out;
  }

  private static int[] everyOther(int count) {
    int[] out = new int[(count + 1) / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = i * 2;
    }
    return out;
  }

  private static int[] everyThird(int count) {
    int[] out = new int[(count + 2) / 3];
    for (int i = 0; i < out.length; i++) {
      out[i] = i * 3;
    }
    return out;
  }

  private static long[] reversed(int[] positions, int count) {
    long[] out = new long[count];
    for (int i = 0; i < count; i++) {
      out[i] = positions[count - 1 - i];
    }
    return out;
  }
}
