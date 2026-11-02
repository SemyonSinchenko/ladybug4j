package io.github.semyonsinchenko.ladybug4j.spike.exec;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.foreign.Arena;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Correctness gates timing: every variant, in every kernel form it has, equals the row reference on
 * every grid cell. Each cell also runs as a tail batch over sliced buffers whose validity starts
 * mid-word, and the base cells run with each selection form, with nulls, and with an empty
 * selection. Errors must match in node and row.
 */
class VariantEquivalenceTest {
  private static final long MEMORY_BYTES = 2L << 20;
  private static final int CHECKED_BATCHES = 3;

  /** A data layout under test: element offset of every batch column and rows per batch. */
  private record Layout(int offset, int rows) {}

  private static final List<Layout> LAYOUTS = List.of(new Layout(0, 2048), new Layout(3, 1001));

  static Stream<Arguments> cells() {
    List<String> cells = new ArrayList<>(Grid.CELLS);
    cells.addAll(Grid.SWEEP_CELLS);
    for (String base :
        List.of(
            "arith:DEC128:d4:s100:n0:all:cache:e0",
            "arith:TIMESTAMP:d4:s100:n0:all:cache:e0",
            "case:INT64:d3:s100:n0:all:cache:e0",
            "case:TIMESTAMP:d2:s100:n0:all:cache:e0",
            "case:DEC128:d2:s100:n0:all:cache:e0",
            "case:DOUBLE:d2:s100:n0:all:cache:e0",
            "conj:INT64:d3:s10:n0:all:cache:e0",
            "conj:DOUBLE:d3:s10:n0:all:cache:e0",
            "conj:TIMESTAMP:d3:s10:n0:all:cache:e0",
            "filter:DEC128:d4:s10:n0:all:cache:e0",
            "filter:DOUBLE:d4:s50:n0:all:cache:e0",
            "classA:DEC64:d0:s10:n0:all:cache:e0",
            "classB:DEC64:d0:s100:n0:all:cache:e0",
            "csr:DEC64:d0:s10:n0:all:cache:e0",
            "probe:DEC64:d0:s100:n0:all:cache:e0")) {
      for (String selection : List.of("all", "idx", "bits")) {
        for (String nulls : List.of("n0", "n10", "n50")) {
          String[] f = base.split(":");
          f[4] = nulls;
          f[5] = selection;
          cells.add(String.join(":", f));
        }
      }
    }
    cells.add("filter:INT64:d4:s0.1:n50:idx:cache:e0");
    cells.add("arith:INT64:d16:s100:n10:bits:cache:e10");
    cells.add("filter:INT64:d2:s50:n10:idx:cache:e1");
    // vectorizable chains (ADD, SUB) with overflows exercise variant 3's scalar fallback
    cells.add("arith:INT64:d2:s100:n0:all:cache:e1");
    cells.add("arith:INT64:d2:s100:n10:all:cache:e10");
    cells.add("arith:INT64:d2:s100:n0:bits:cache:e10");
    cells.add("filter:INT64:d2:s50:n0:bits:cache:e10");
    cells.add("filter:INT64:d2:s50:n50:all:cache:e1");
    // the adaptive chooser switching between vector and scalar per batch, with nulls and errors
    cells.add("lin:INT64:d4:s100:n10:mix:cache:e0");
    cells.add("linf:INT64:d4:s30:n50:mix:cache:e10");
    cells.add("lin:DOUBLE:d3:s100:n0:mix:cache:e0");
    return cells.stream().distinct().map(Arguments::of);
  }

  @ParameterizedTest
  @MethodSource("cells")
  void everyVariantEqualsTheRowReference(String cell) {
    for (Layout layout : LAYOUTS) {
      try (Arena arena = Arena.ofShared()) {
        Grid.Dataset data = Grid.build(cell, arena, MEMORY_BYTES, layout.offset(), layout.rows());
        RowReference reference = new RowReference(data.stage());
        Column outColumn =
            data.stage().kind() == Stage.Kind.PROJECT
                ? Column.allocate(
                    arena,
                    data.stage().expr().type(),
                    data.stage().expr().scale(),
                    layout.offset(),
                    layout.rows())
                : null;
        Output output = new Output(Grid.BATCH_ROWS, outColumn);
        for (Variant variant : Variant.values()) {
          if (!variant.supports(data.stage())) {
            continue;
          }
          for (KernelForm form : forms(variant)) {
            Evaluator evaluator = variant.compile(data.stage(), form, arena, Grid.BATCH_ROWS);
            String what = cell + " " + variant + "/" + form + " " + layout;
            for (int b = 0; b < Math.min(CHECKED_BATCHES, data.batches().length); b++) {
              assertBatch(what + " batch " + b, reference, evaluator, data.batches()[b], output);
            }
          }
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource("emptyCells")
  void anEmptySelectionSelectsNothing(String cell) {
    try (Arena arena = Arena.ofShared()) {
      Grid.Dataset data = Grid.build(cell, arena, MEMORY_BYTES, 0, 2048);
      Batch full = data.batches()[0];
      Batch empty = new Batch(full.columns, full.rowCount, new Selection(2048));
      empty.selection.setIndexed(new int[0], 0);
      empty.csrOffsets = full.csrOffsets;
      empty.hashKeys = full.hashKeys;
      empty.hashRows = full.hashRows;
      empty.hashMask = full.hashMask;
      Output output = new Output(Grid.BATCH_ROWS, null);
      for (Variant variant : Variant.values()) {
        if (variant.supports(data.stage())) {
          Evaluator evaluator = variant.compile(data.stage(), KernelForm.CALL, arena, 2048);
          assertEquals(0, evaluator.run(empty, output), cell + " " + variant);
        }
      }
    }
  }

  static Stream<Arguments> emptyCells() {
    return Stream.of(
            "filter:INT64:d4:s50:n0:all:cache:e0",
            "conj:INT64:d3:s50:n10:all:cache:e0",
            "csr:DEC64:d0:s10:n0:all:cache:e0",
            "probe:DEC64:d0:s100:n10:all:cache:e0")
        .map(Arguments::of);
  }

  private static List<KernelForm> forms(Variant variant) {
    return switch (variant) {
      case INTERPRETER, FUSED -> List.of(KernelForm.CALL, KernelForm.INLINE);
      case FUSED_VECTOR, FUSED_CLASSFILE, ADAPTIVE -> List.of(KernelForm.CALL);
    };
  }

  private static void assertBatch(
      String what, RowReference reference, Evaluator evaluator, Batch batch, Output output) {
    RowReference.Result expected;
    try {
      expected = reference.evaluate(batch);
    } catch (EvaluationException error) {
      try {
        evaluator.run(batch, output);
        fail(what + ": expected overflow at node " + error.node() + " row " + error.row());
      } catch (EvaluationException actual) {
        assertEquals(error.node(), actual.node(), what + ": failing node");
        assertEquals(error.row(), actual.row(), what + ": failing row");
      }
      return;
    }
    int count;
    try {
      count = evaluator.run(batch, output);
    } catch (EvaluationException unexpected) {
      throw new AssertionError(what + ": unexpected " + unexpected.getMessage(), unexpected);
    }
    Stage stage = reference.stage();
    switch (stage.kind()) {
      case FILTER -> {
        assertEquals(expected.positions().length, count, what + ": selected count");
        assertArrayEquals(
            expected.positions(), Arrays.copyOf(output.positions, count), what + ": positions");
      }
      case COUNT -> assertEquals(expected.count(), count, what + ": count");
      case PROJECT -> {
        Column out = output.column;
        for (int row = 0; row < batch.rowCount; row++) {
          if (!batch.selection.contains(row, batch.rowCount)) {
            continue;
          }
          Object value = expected.values()[row];
          boolean valid = out.noNulls || out.isValid(row);
          if (value == null) {
            assertTrue(!valid, what + ": row " + row + " should be null");
            continue;
          }
          assertTrue(valid, what + ": row " + row + " should be valid");
          Object actual =
              switch (out.type) {
                case DOUBLE -> out.getDouble(row);
                case DEC128 -> RowReference.int128(out.getHigh(row), out.getLow(row));
                default -> BigInteger.valueOf(out.getLong(row));
              };
          assertEquals(value, actual, what + ": row " + row);
        }
      }
    }
  }
}
