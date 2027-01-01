package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Steady-state budgets of the scalar evaluators: a warmed batch allocates only its view shells -
 * one per input child of every function node, one per function result, and one per filter - which
 * does not grow with the row count, and the governor records no allocation after the first batch.
 */
class ExpressionAllocationBudgetTest {

  /** One {@code VectorView} shell, with headroom. */
  private static final long VIEW_SHELL_BYTES = 64;

  /** Input vector slots: INT64, DATE, STRING (valid dates), BOOL, two internal-ID columns. */
  private static final ExpressionDescription INT64 = ref(LogicalTypeId.INT64, 0, 0);

  private static final ExpressionDescription DATE = ref(LogicalTypeId.DATE, 0, 1);
  private static final ExpressionDescription STRING = ref(LogicalTypeId.STRING, 0, 2);
  private static final ExpressionDescription BOOL = ref(LogicalTypeId.BOOL, 0, 3);
  private static final ExpressionDescription ID = ref(LogicalTypeId.INTERNAL_ID, 0, 4);
  private static final ExpressionDescription OTHER_ID = ref(LogicalTypeId.INTERNAL_ID, 0, 5);

  /** An INT128 column and a DECIMAL(38, 10) column, both 16 bytes per row. */
  private static final LogicalType INT128_TYPE = LogicalType.of(LogicalTypeId.INT128);

  private static final LogicalType DECIMAL_38 = LogicalType.decimal(38, 10);
  private static final ExpressionDescription INT128 = Descriptions.ref(INT128_TYPE, 0, 6);
  private static final ExpressionDescription DECIMAL = Descriptions.ref(DECIMAL_38, 0, 7);

  /** A TIMESTAMP_NS column and a TIMESTAMP column, both 8 bytes per row. */
  private static final ExpressionDescription TIMESTAMP_NS =
      Descriptions.ref(LogicalType.of(LogicalTypeId.TIMESTAMP_NS), 0, 8);

  private static final ExpressionDescription TIMESTAMP =
      Descriptions.ref(LogicalType.of(LogicalTypeId.TIMESTAMP), 0, 9);

  private record Case(String name, ExpressionDescription description, int views, boolean filter) {}

  private static final List<Case> CASES =
      List.of(
          new Case(
              "INT64 = literal", call("EQUALS", INT64, literal(LogicalTypeId.INT64, 7L)), 3, false),
          new Case("DATE < DATE", call("LESS_THAN", DATE, DATE), 3, false),
          new Case(
              "STRING >= literal",
              call("GREATER_THAN_EQUALS", STRING, string("2020-06")),
              3,
              false),
          new Case("BOOL <> BOOL", call("NOT_EQUALS", BOOL, BOOL), 3, false),
          new Case("ID = ID", call("EQUALS", ID, OTHER_ID), 3, false),
          new Case("AND", call("AND", BOOL, BOOL), 3, false),
          new Case("OR", call("OR", BOOL, BOOL), 3, false),
          new Case("IS_NOT_NULL", call("IS_NOT_NULL", STRING), 2, false),
          new Case("IS_NULL", call("IS_NULL", STRING), 2, false),
          new Case("INT64 + literal", call("+", INT64, literal(LogicalTypeId.INT64, 7L)), 3, false),
          new Case("INT64 - literal", call("-", INT64, literal(LogicalTypeId.INT64, 7L)), 3, false),
          new Case("INT64 * literal", call("*", INT64, literal(LogicalTypeId.INT64, 7L)), 3, false),
          new Case("INT64 / literal", call("/", INT64, literal(LogicalTypeId.INT64, 7L)), 3, false),
          new Case("INT64 % literal", call("%", INT64, literal(LogicalTypeId.INT64, 7L)), 3, false),
          new Case("NEGATE", call("NEGATE", INT64), 2, false),
          new Case("INT128 + INT128", call("+", INT128, INT128), 3, false),
          new Case(
              "INT128 * literal",
              call(
                  "*",
                  INT128,
                  literal(
                      LogicalTypeId.INT128,
                      new io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128(3, 0))),
              3,
              false),
          new Case("INT128 / INT128", call("/", INT128, INT128), 3, false),
          // The flat divisor's two-word reciprocal is read once per batch.
          new Case(
              "INT128 / literal",
              call(
                  "/",
                  INT128,
                  literal(
                      LogicalTypeId.INT128,
                      new io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128(
                          1_000_003, 0))),
              3,
              false),
          new Case(
              "INT128 % literal",
              call(
                  "%",
                  INT128,
                  literal(
                      LogicalTypeId.INT128,
                      new io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128(-97, -1))),
              3,
              false),
          new Case("NEGATE INT128", call("NEGATE", INT128), 2, false),
          new Case("ABS INT128", call("ABS", INT128), 2, false),
          new Case(
              "FLOOR DECIMAL(38, 10)",
              Descriptions.call("FLOOR", LogicalType.decimal(38, 0), DECIMAL),
              2,
              false),
          new Case(
              "CEIL DECIMAL(38, 10)",
              Descriptions.call("CEIL", LogicalType.decimal(38, 0), DECIMAL),
              2,
              false),
          new Case("ABS DECIMAL(38, 10)", Descriptions.call("ABS", DECIMAL_38, DECIMAL), 2, false),
          new Case(
              "GAMMA of a DOUBLE cast",
              call("GAMMA", Descriptions.cast(INT64, LogicalType.of(LogicalTypeId.DOUBLE))),
              3,
              false),
          new Case(
              "LGAMMA of a DOUBLE cast",
              call("LGAMMA", Descriptions.cast(INT64, LogicalType.of(LogicalTypeId.DOUBLE))),
              3,
              false),
          new Case(
              "DECIMAL(38, 10) + DECIMAL(38, 10)",
              Descriptions.call("+", DECIMAL_38, DECIMAL, DECIMAL),
              3,
              false),
          new Case(
              "DECIMAL(38, 10) - DECIMAL(38, 10)",
              Descriptions.call("-", DECIMAL_38, DECIMAL, DECIMAL),
              3,
              false),
          new Case(
              "DECIMAL(38, 10) % DECIMAL(38, 10)",
              Descriptions.call("%", DECIMAL_38, DECIMAL, DECIMAL), 3, false),
          // Divisors with one and with two words in use: both long-division paths.
          new Case(
              "DECIMAL(38, 10) / DECIMAL(38, 10)",
              Descriptions.call("/", LogicalType.decimal(38, 6), DECIMAL, DECIMAL),
              3,
              false),
          // Two alternatives and an ELSE: per batch, the branch views it reads, the WHEN results,
          // the THEN result, and the writer's output view.
          new Case(
              "CASE",
              new ExpressionDescription.Case(
                  java.util.List.of(
                      call("GREATER_THAN", INT64, literal(LogicalTypeId.INT64, 9L)),
                      call("GREATER_THAN", INT64, literal(LogicalTypeId.INT64, 3L))),
                  java.util.List.of(
                      call("/", literal(LogicalTypeId.INT64, 100L), INT64),
                      literal(LogicalTypeId.INT64, 1L)),
                  INT64,
                  io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.INT64,
                  new SourceRef(0, 4, 1, 0, "CASE")),
              14,
              false),
          // Spec scenario "No allocation per value" of the timestamp cast kernels.
          new Case(
              "CAST TIMESTAMP_NS AS TIMESTAMP",
              Descriptions.cast(TIMESTAMP_NS, LogicalType.of(LogicalTypeId.TIMESTAMP)),
              2,
              false),
          new Case(
              "CAST TIMESTAMP AS DATE",
              Descriptions.cast(TIMESTAMP, LogicalType.of(LogicalTypeId.DATE)),
              2,
              false),
          new Case("CONTAINS", call("CONTAINS", STRING, string("-0")), 3, false),
          new Case("TO_DATE", call("TO_DATE", STRING), 2, false),
          // One-pass filters, a dense loop (INT64 against a literal) and a per-row
          // loop (STRING), each writing the survivors without a result view.
          new Case(
              "filter INT64 < literal",
              call("LESS_THAN", INT64, literal(LogicalTypeId.INT64, 7L)),
              2,
              true),
          new Case(
              "filter STRING >= literal",
              call("GREATER_THAN_EQUALS", STRING, string("2020-06")),
              2,
              true),
          new Case("INT64 + INT64", call("+", INT64, INT64), 3, false),
          new Case("INT64 * INT64", call("*", INT64, INT64), 3, false),
          new Case(
              "filter INT64 > literal AND CONTAINS",
              call(
                  "AND",
                  call("GREATER_THAN", INT64, literal(LogicalTypeId.INT64, 3L)),
                  call("CONTAINS", STRING, string("-1"))),
              10,
              true),
          // A right operand that may raise runs over the narrowed selection of the
          // rows the left leaves undecided; per batch, the operand and result views of TO_DATE and
          // LESS_THAN, the two operand views read by the short-circuit, and its output view.
          new Case(
              "BOOL AND TO_DATE < DATE",
              call("AND", BOOL, call("LESS_THAN", call("TO_DATE", STRING), DATE)),
              8,
              false),
          new Case(
              "filter BOOL OR TO_DATE < DATE",
              call("OR", BOOL, call("LESS_THAN", call("TO_DATE", STRING), DATE)),
              8,
              true));

  @Tag("allocation")
  @Test
  @Timeout(300)
  void warmedBatchesAllocateOnlyTheirViewShells() {
    for (SelectionForm form : SelectionForm.values()) {
      try (Workload few = new Workload(64, form);
          Workload many = new Workload(2048, form)) {
        for (Case c : CASES) {
          Runnable fewBatch = few.batch(c);
          Runnable manyBatch = many.batch(c);
          for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP / 4; i++) {
            fewBatch.run();
            manyBatch.run();
          }
          long fewOwners = few.batch.ownersAllocated();
          long manyOwners = many.batch.ownersAllocated();
          String name = c.name() + " " + form;
          long fewBytes = AllocationBudget.bytesPerIteration(1000, 1000, fewBatch);
          long manyBytes = AllocationBudget.bytesPerIteration(1000, 1000, manyBatch);
          AllocationBudget.assertRowCountIndependent(name, fewBytes, manyBytes, 32);
          long budget = c.views() * VIEW_SHELL_BYTES;
          for (long bytes : new long[] {fewBytes, manyBytes}) {
            if (bytes > budget) {
              throw new AssertionError(
                  name + " allocated " + bytes + " bytes per batch; budget " + budget);
            }
          }
          assertEquals(fewOwners, few.batch.ownersAllocated(), name + ": governor allocation");
          assertEquals(manyOwners, many.batch.ownersAllocated(), name + ": governor allocation");
        }
      }
    }
  }

  /** One chunk of every benchmark type at {@code rows} rows, selected in {@code form}. */
  private static final class Workload implements AutoCloseable {
    final Batch batch = new Batch();
    final int rows;
    final SelectionForm form;
    final SelectionVector selection;
    final int selected;

    Workload(int rows, SelectionForm form) {
      this.rows = rows;
      this.form = form;
      int chunk = batch.addChunk(rows);
      var state = batch.chunk(chunk).state();
      Long[] longs = new Long[rows];
      Integer[] dates = new Integer[rows];
      String[] strings = new String[rows];
      Boolean[] bools = new Boolean[rows];
      long[] tables = new long[rows];
      long[] offsets = new long[rows];
      for (int i = 0; i < rows; i++) {
        longs[i] = i % 11 == 0 ? null : (long) (i % 13);
        dates[i] = i % 7 == 0 ? null : 18000 + i;
        strings[i] = i % 5 == 0 ? null : "2020-0" + (1 + i % 9) + "-1" + (i % 9);
        bools[i] = i % 3 == 0 ? null : i % 2 == 0;
        tables[i] = i % 2;
        offsets[i] = i / 3;
      }
      batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, longs));
      batch.add(chunk, TestVectors.int32(state, batch.governor, batch.scope, dates));
      batch.add(chunk, TestVectors.strings(state, batch.governor, batch.scope, strings));
      batch.add(chunk, TestVectors.bools(state, batch.governor, batch.scope, bools));
      batch.add(chunk, TestVectors.ids(state, batch.governor, batch.scope, tables, offsets));
      batch.add(chunk, TestVectors.ids(state, batch.governor, batch.scope, offsets, tables));
      // Non-zero values with both words in use, so no division fails and the carries are real.
      for (int column = 0; column < 2; column++) {
        ValueVector wide =
            ValueVector.allocate(
                VectorLayout.fixedWidth(16, true), rows, state, batch.governor, batch.scope);
        for (int i = 0; i < rows; i++) {
          if (i % 9 == 0) {
            wide.setNull(i);
          } else {
            wide.setInt128(i, -1L - i, i % 2);
          }
        }
        wide.setBaseAndCount(0, rows);
        batch.add(chunk, wide);
      }
      // Timestamps before and after the epoch with remainders below a microsecond and a day.
      Long[] nanos = new Long[rows];
      Long[] micros = new Long[rows];
      for (int i = 0; i < rows; i++) {
        nanos[i] = i % 6 == 0 ? null : (i - rows / 2) * 1_000_003L;
        micros[i] = i % 8 == 0 ? null : (i - rows / 2) * 3_600_000_001L;
      }
      batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, nanos));
      batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, micros));
      int[] positions = new int[rows / 2];
      for (int i = 0; i < positions.length; i++) {
        positions[i] = 2 * i + 1;
      }
      selected = form == SelectionForm.ALL ? rows : positions.length;
      selection =
          form == SelectionForm.ALL
              ? null
              : TestVectors.selection(form, positions, rows, batch.governor, batch.scope);
      restoreSelection();
    }

    /** One steady-state batch: restore the input selection, then evaluate or filter. */
    Runnable batch(Case c) {
      ExpressionEvaluator evaluator = batch.evaluator(c.description());
      DataChunk chunk = batch.chunk(0);
      return c.filter()
          ? () -> {
            restoreSelection();
            evaluator.select(chunk);
          }
          : () -> {
            restoreSelection();
            evaluator.evaluate();
          };
    }

    void restoreSelection() {
      DataChunk chunk = batch.chunk(0);
      if (selection == null) {
        chunk.selectAll(rows);
      } else {
        chunk.setSelection(selection);
        chunk.setCount(selected);
      }
    }

    @Override
    public void close() {
      if (selection != null) {
        selection.close();
      }
      batch.close();
    }
  }
}
