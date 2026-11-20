package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class CountInputsTest {

  private static final int CAPACITY = 200;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("count", ScopeRole.WORKER);
    state = DataChunkState.create(CAPACITY, governor, scope);
  }

  @AfterEach
  void tearDown() {
    state.close();
    scope.close();
  }

  @Test
  void nativeCountsWithAndWithoutMultiplicity() {
    List<String[]> rows = ExpressionCases.records("row");
    Long[] int64 = new Long[rows.size()];
    Integer[] dates = new Integer[rows.size()];
    Boolean[] bools = new Boolean[rows.size()];
    String[] strings = new String[rows.size()];
    for (int i = 0; i < rows.size(); i++) {
      int64[i] = ExpressionCases.int64(rows.get(i)[1]);
      dates[i] = ExpressionCases.int32(rows.get(i)[2]);
      strings[i] = ExpressionCases.text(rows.get(i)[3]);
      bools[i] = ExpressionCases.truth(rows.get(i)[4]);
    }
    ValueVector[] vectors = {
      TestVectors.int64(state, governor, scope, int64),
      TestVectors.int32(state, governor, scope, dates),
      TestVectors.strings(state, governor, scope, strings),
      TestVectors.bools(state, governor, scope, bools)
    };
    List<String> types = List.of("INT64", "DATE", "STRING", "BOOL");
    SelectionVector all = SelectionVector.all(0, rows.size());
    int checked = 0;
    for (String[] record : ExpressionCases.records("count")) {
      long multiplicity = Long.parseLong(record[1]);
      long expected = Long.parseLong(record[2]);
      long actual =
          record[0].equals("STAR")
              ? CountInputs.countStar(all, multiplicity)
              : CountInputs.countValid(vectors[types.indexOf(record[0])], all, multiplicity);
      assertEquals(expected, actual, String.join(" ", record));
      checked++;
    }
    assertEquals(10, checked);
    for (ValueVector vector : vectors) {
      vector.close();
    }
  }

  @Test
  void everySelectionFormAndSliceCountsTheSameValidRows() {
    Long[] values = new Long[150];
    for (int i = 0; i < values.length; i++) {
      values[i] = i % 3 == 0 ? null : (long) i;
    }
    int[] positions = {0, 1, 2, 5, 63, 64, 65, 66, 100, 127, 128, 149};
    long validSelected = 0;
    for (int position : positions) {
      validSelected += position % 3 == 0 ? 0 : 1;
    }
    try (ValueVector vector = TestVectors.int64(state, governor, scope, values)) {
      for (SelectionForm form : List.of(SelectionForm.INDEXED, SelectionForm.BITMASK)) {
        try (SelectionVector selection =
            TestVectors.selection(form, positions, values.length, governor, scope)) {
          assertEquals(3 * validSelected, CountInputs.countValid(vector, selection, 3), "" + form);
          assertEquals(3L * positions.length, CountInputs.countStar(selection, 3));
        }
      }
      // Rows 51, 54, ..., 147 of [50, 150) are null.
      assertEquals(67, CountInputs.countValid(vector, SelectionVector.all(50, 100), 1));
      // A slice at an unaligned base: slice row r is vector row r + 7.
      try (ValueVector slice = vector.slice(7, 140)) {
        int[] shifted = {0, 1, 2, 56, 57, 58, 59, 120, 139};
        long expected = 0;
        for (int position : shifted) {
          expected += (position + 7) % 3 == 0 ? 0 : 1;
        }
        for (SelectionForm form : List.of(SelectionForm.INDEXED, SelectionForm.BITMASK)) {
          try (SelectionVector selection =
              TestVectors.selection(form, shifted, 140, governor, scope)) {
            assertEquals(expected, CountInputs.countValid(slice, selection, 1), form + " slice");
          }
        }
        long allExpected = 0;
        for (int row = 0; row < 140; row++) {
          allExpected += (row + 7) % 3 == 0 ? 0 : 1;
        }
        assertEquals(allExpected, CountInputs.countValid(slice, SelectionVector.all(0, 140), 1));
      }
    }
  }

  @Test
  void factorizedMultiplicityCountsTheFlattenedTuplesWithoutFlattening() {
    // A flat counted vector selects one row; the other unflat domain selects 7 rows and the result
    // set multiplicity is 2, so the flattened tuple count is 14.
    try (ValueVector flat = TestVectors.int64(state, governor, scope, null, 4L);
        SelectionVector single =
            TestVectors.selection(SelectionForm.INDEXED, new int[] {1}, 2, governor, scope);
        SelectionVector nullRow =
            TestVectors.selection(SelectionForm.INDEXED, new int[] {0}, 2, governor, scope)) {
      assertEquals(14, CountInputs.countValid(flat, single, 7 * 2));
      assertEquals(0, CountInputs.countValid(flat, nullRow, 7 * 2));
    }
  }

  @Test
  void allValidVectorsCountWithoutReadingValidity() {
    try (ValueVector vector = TestVectors.int64(state, governor, scope, 1L, 2L, 3L)) {
      assertFalse(vector.mayHaveNulls());
      assertEquals(6, CountInputs.countValid(vector, SelectionVector.all(0, 3), 2));
    }
  }

  @Test
  void overflowFailsInsteadOfWrapping() {
    SelectionVector three = SelectionVector.all(0, 3);
    ArithmeticException failure =
        assertThrows(
            ArithmeticException.class, () -> CountInputs.countStar(three, Long.MAX_VALUE / 2));
    assertEquals(
        "count overflow: 3 rows times multiplicity " + Long.MAX_VALUE / 2, failure.getMessage());
    assertThrows(IllegalArgumentException.class, () -> CountInputs.countStar(three, -1));
  }

  @Test
  void selectionPastTheVectorRowsIsRejected() {
    try (ValueVector vector = TestVectors.int64(state, governor, scope, 1L, 2L)) {
      assertThrows(
          IllegalArgumentException.class,
          () -> CountInputs.countValid(vector, SelectionVector.all(0, 3), 1));
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(120)
  void steadyStateCountsAllocateOnlyTheViewShell() {
    Long[] values = new Long[CAPACITY];
    int[] even = new int[CAPACITY / 2];
    for (int i = 0; i < CAPACITY; i++) {
      values[i] = i % 4 == 0 ? null : (long) i;
    }
    for (int i = 0; i < even.length; i++) {
      even[i] = 2 * i;
    }
    long[] sink = new long[1];
    try (ValueVector vector = TestVectors.int64(state, governor, scope, values);
        SelectionVector indexed =
            TestVectors.selection(SelectionForm.INDEXED, even, CAPACITY, governor, scope);
        SelectionVector bitmask =
            TestVectors.selection(SelectionForm.BITMASK, even, CAPACITY, governor, scope)) {
      SelectionVector all = SelectionVector.all(0, CAPACITY);
      for (SelectionVector selection : List.of(all, indexed, bitmask)) {
        AllocationBudget.assertAtMost(
            "countValid " + selection.form(),
            64,
            () -> sink[0] += CountInputs.countValid(vector, selection, 1));
      }
    }
  }
}
