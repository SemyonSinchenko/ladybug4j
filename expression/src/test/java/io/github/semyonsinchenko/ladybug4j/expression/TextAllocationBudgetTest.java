package io.github.semyonsinchenko.ladybug4j.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Warmed {@code CONCAT}, {@code CONCAT_WS}, {@code STRING_SPLIT} and {@code LEVENSHTEIN} kernels,
 * {@code LOWER}'s word-wise ASCII path, the casts of numbers, decimals, dates and timestamps to
 * {@code STRING} and the casts of {@code STRING} to numbers, decimals and {@code BOOL} allocate no
 * object per value: a batch of 2048 rows allocates no more than a batch of 64 rows, both within the
 * batch's shell allowance.
 */
@Timeout(600)
class TextAllocationBudgetTest {

  /** The output and operand view shells of one batch, in bytes. */
  private static final long BATCH_SHELL_BYTES = 2048;

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private record Case(String name, ExpressionDescription description) {}

  /** A variable-arity call of {@code name} over {@code operands}, with its {@code [ANY]} kernel. */
  private static ExpressionDescription variadic(String name, ExpressionDescription... operands) {
    List<LogicalTypeId> types = new ArrayList<>();
    for (ExpressionDescription operand : operands) {
      types.add(operand.type());
    }
    FunctionOverload overload = REGISTRY.lookup(name).orElseThrow().matchScalar(types);
    return new ExpressionDescription.Function(
        overload,
        KernelDescriptors.lookup(overload.scalarImplementation(), List.of(PhysicalTypeId.ANY))
            .orElseThrow(),
        List.of(operands),
        LogicalType.STRING,
        Descriptions.source(name));
  }

  private static ExpressionDescription reference(LogicalType type, int column, String name) {
    return new ExpressionDescription.Reference(
        type, new DataPos(0, column), Descriptions.source(name));
  }

  private static List<Case> cases() {
    ExpressionDescription a =
        new ExpressionDescription.Reference(
            LogicalType.STRING, new DataPos(0, 0), Descriptions.source("a"));
    ExpressionDescription b =
        new ExpressionDescription.Reference(
            LogicalType.STRING, new DataPos(0, 1), Descriptions.source("b"));
    ExpressionDescription n =
        new ExpressionDescription.Reference(
            LogicalType.INT64, new DataPos(0, 2), Descriptions.source("n"));
    ExpressionDescription number = reference(LogicalType.STRING, 3, "number");
    ExpressionDescription truth = reference(LogicalType.STRING, 4, "truth");
    ExpressionDescription floating = reference(LogicalType.of(LogicalTypeId.DOUBLE), 5, "floating");
    ExpressionDescription decimal = reference(LogicalType.decimal(18, 3), 6, "decimal");
    ExpressionDescription date = reference(LogicalType.of(LogicalTypeId.DATE), 7, "date");
    ExpressionDescription timestamp =
        reference(LogicalType.of(LogicalTypeId.TIMESTAMP), 8, "timestamp");
    return List.of(
        new Case(
            "CAST(INT64 AS STRING)", Descriptions.call("_CAST_TO_STRING", LogicalType.STRING, n)),
        new Case(
            "CAST(DOUBLE AS STRING)",
            Descriptions.call("_CAST_TO_STRING", LogicalType.STRING, floating)),
        new Case(
            "CAST(DECIMAL AS STRING)",
            Descriptions.call("_DECIMAL_TO_TEXT", LogicalType.STRING, decimal)),
        new Case(
            "CAST(DATE AS STRING)", Descriptions.call("_DATE_TO_TEXT", LogicalType.STRING, date)),
        new Case(
            "CAST(TIMESTAMP AS STRING)",
            Descriptions.call("_TIMESTAMP_TO_TEXT", LogicalType.STRING, timestamp)),
        new Case(
            "CAST(STRING AS INT64)",
            Descriptions.cast(number, LogicalType.of(LogicalTypeId.INT64))),
        new Case(
            "CAST(STRING AS INT128)",
            Descriptions.cast(number, LogicalType.of(LogicalTypeId.INT128))),
        new Case(
            "CAST(STRING AS DOUBLE)",
            Descriptions.cast(number, LogicalType.of(LogicalTypeId.DOUBLE))),
        new Case(
            "CAST(STRING AS FLOAT)",
            Descriptions.cast(number, LogicalType.of(LogicalTypeId.FLOAT))),
        new Case("CAST(STRING AS DECIMAL)", Descriptions.cast(number, LogicalType.decimal(18, 3))),
        new Case(
            "CAST(STRING AS DECIMAL(38, 5))",
            Descriptions.cast(number, LogicalType.decimal(38, 5))),
        new Case("CAST(STRING AS BOOL)", Descriptions.cast(truth, LogicalType.BOOL)),
        new Case("CONCAT", variadic("CONCAT", a, Descriptions.string("-"), b)),
        new Case("CONCAT_WS", variadic("CONCAT_WS", Descriptions.string(","), a, b)),
        new Case(
            "STRING_SPLIT",
            Descriptions.call(
                "STRING_SPLIT", LogicalType.list(LogicalType.STRING), a, Descriptions.string(" "))),
        new Case("LEVENSHTEIN", Descriptions.call("LEVENSHTEIN", LogicalType.INT64, a, b)),
        // ASCII runs copied once and case-mapped eight bytes at a time.
        new Case("LOWER", Descriptions.call("LOWER", LogicalType.STRING, a)));
  }

  /** One chunk of {@code rows} rows of two short string columns with some nulls. */
  private static Batch workload(int rows) {
    Batch batch = new Batch();
    int chunk = batch.addChunk(rows);
    List<Object> as = new ArrayList<>(rows);
    List<Object> bs = new ArrayList<>(rows);
    List<Object> ns = new ArrayList<>(rows);
    List<Object> numbers = new ArrayList<>(rows);
    List<Object> truths = new ArrayList<>(rows);
    List<Object> floatings = new ArrayList<>(rows);
    List<Object> decimals = new ArrayList<>(rows);
    List<Object> dates = new ArrayList<>(rows);
    List<Object> timestamps = new ArrayList<>(rows);
    for (int r = 0; r < rows; r++) {
      ns.add(r % 17 == 0 ? null : (r % 2 == 0 ? -1L : 1L) * r * 1_000_003L);
      // Integer texts, with spaces and a sign, that every numeric target parses.
      numbers.add(
          r % 19 == 0 ? null : (r % 3 == 0 ? " -" : "") + r * 7919L + (r % 5 == 0 ? " " : ""));
      truths.add(r % 23 == 0 ? null : new String[] {"true", "F", " 1 ", "False"}[r % 4]);
      floatings.add(r % 29 == 0 ? null : (r % 2 == 0 ? -1 : 1) * r * 1.0e3 / 7.0);
      decimals.add(r % 31 == 0 ? null : (r % 2 == 0 ? -1L : 1L) * r * 1_000_003_017L);
      dates.add(r % 37 == 0 ? null : r * 97 - 800_000);
      timestamps.add(r % 41 == 0 ? null : (r - 1000L) * 86_400_000_123L);
      as.add(r % 11 == 0 ? null : "ab c" + "d".repeat(r % 4) + " é" + (char) ('a' + r % 5));
      bs.add(r % 13 == 0 ? null : "abd" + (char) ('a' + r % 7));
    }
    batch.add(
        chunk,
        NestedTestValues.vector(
            LogicalType.STRING, as, batch.chunk(chunk).state(), batch.governor, batch.scope));
    batch.add(
        chunk,
        NestedTestValues.vector(
            LogicalType.STRING, bs, batch.chunk(chunk).state(), batch.governor, batch.scope));
    batch.add(
        chunk,
        NestedTestValues.vector(
            LogicalType.INT64, ns, batch.chunk(chunk).state(), batch.governor, batch.scope));
    for (Object[] column :
        new Object[][] {
          {LogicalType.STRING, numbers},
          {LogicalType.STRING, truths},
          {LogicalType.of(LogicalTypeId.DOUBLE), floatings},
          {LogicalType.decimal(18, 3), decimals},
          {LogicalType.of(LogicalTypeId.DATE), dates},
          {LogicalType.of(LogicalTypeId.TIMESTAMP), timestamps}
        }) {
      batch.add(
          chunk,
          NestedTestValues.vector(
              (LogicalType) column[0],
              (List<?>) column[1],
              batch.chunk(chunk).state(),
              batch.governor,
              batch.scope));
    }
    batch.select(chunk, SelectionForm.ALL, null, rows);
    return batch;
  }

  @Tag("allocation")
  @Test
  void warmedTextBatchesAllocateOnlyTheirShells() {
    for (Case c : cases()) {
      for (int rows : new int[] {64, 2048}) {
        try (Batch batch = workload(rows)) {
          ExpressionEvaluator evaluator = batch.evaluator(c.description());
          Runnable run = evaluator::evaluate;
          for (int i = 0; i < 2_000; i++) {
            run.run();
          }
          long owners = batch.ownersAllocated();
          long bytes = AllocationBudget.bytesPerIteration(200, 500, run);
          assertEquals(owners, batch.ownersAllocated(), c.name() + ": governed allocation");
          assertTrue(
              bytes <= BATCH_SHELL_BYTES,
              c.name() + " allocated " + bytes + " bytes per batch of " + rows + " rows");
        }
      }
    }
  }
}
