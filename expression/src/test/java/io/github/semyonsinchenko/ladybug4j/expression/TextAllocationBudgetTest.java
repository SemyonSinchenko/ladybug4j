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
 * {@code LOWER}'s word-wise ASCII path and the integer-to-{@code STRING} cast allocate no object
 * per value: a batch of 2048 rows allocates no more than a batch of 64 rows, both within the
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
    return List.of(
        new Case(
            "CAST(INT64 AS STRING)", Descriptions.call("_INTEGER_TO_TEXT", LogicalType.STRING, n)),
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
    for (int r = 0; r < rows; r++) {
      ns.add(r % 17 == 0 ? null : (r % 2 == 0 ? -1L : 1L) * r * 1_000_003L);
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
