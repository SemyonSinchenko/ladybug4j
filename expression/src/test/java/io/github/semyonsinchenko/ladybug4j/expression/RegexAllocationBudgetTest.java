package io.github.semyonsinchenko.ladybug4j.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Warmed regex kernels over a constant pattern allocate no object per value: the pattern compiles
 * once per evaluator, each value is matched in the cache's reused scratch by the pattern's one
 * SafeRE matcher, re-targeted per value, and results go to the batch's reused writers. A batch of
 * 2048 rows allocates no more than a batch of 64 rows, both within the batch's shell allowance.
 */
@Timeout(600)
class RegexAllocationBudgetTest {

  /** The output and operand view shells of one batch, in bytes. */
  private static final long BATCH_SHELL_BYTES = 2048;

  private static final LogicalType STRINGS = LogicalType.list(LogicalType.STRING);

  private record Case(String name, ExpressionDescription description) {}

  private static List<Case> cases() {
    ExpressionDescription value =
        new ExpressionDescription.Reference(
            LogicalType.STRING, new DataPos(0, 0), Descriptions.source("s"));
    return List.of(
        new Case(
            "REGEXP_MATCHES",
            Descriptions.call(
                "REGEXP_MATCHES", LogicalType.BOOL, value, Descriptions.string("b+c"))),
        new Case(
            "REGEXP_FULL_MATCH",
            Descriptions.call(
                "REGEXP_FULL_MATCH", LogicalType.BOOL, value, Descriptions.string("[a-e ]+"))),
        new Case(
            "REGEXP_REPLACE",
            Descriptions.call(
                "REGEXP_REPLACE",
                LogicalType.STRING,
                value,
                Descriptions.string("(a)"),
                Descriptions.string("<\\1>"),
                Descriptions.string("g"))),
        new Case(
            "REGEXP_EXTRACT",
            Descriptions.call(
                "REGEXP_EXTRACT",
                LogicalType.STRING,
                value,
                Descriptions.string("([a-e]+) "),
                Descriptions.literal(LogicalTypeId.INT64, 1L))),
        new Case(
            "REGEXP_EXTRACT_ALL",
            Descriptions.call("REGEXP_EXTRACT_ALL", STRINGS, value, Descriptions.string("[a-e]"))),
        new Case(
            "REGEXP_SPLIT_TO_ARRAY",
            Descriptions.call("REGEXP_SPLIT_TO_ARRAY", STRINGS, value, Descriptions.string(" "))));
  }

  /** One chunk of {@code rows} short strings of a few words, every eleventh null. */
  private static Batch workload(int rows) {
    Batch batch = new Batch();
    int chunk = batch.addChunk(rows);
    List<Object> values = new ArrayList<>(rows);
    for (int r = 0; r < rows; r++) {
      values.add(r % 11 == 0 ? null : "ab" + "c".repeat(r % 4) + " da é" + (char) ('a' + r % 5));
    }
    batch.add(
        chunk,
        NestedTestValues.vector(
            LogicalType.STRING, values, batch.chunk(chunk).state(), batch.governor, batch.scope));
    batch.select(chunk, SelectionForm.ALL, null, rows);
    return batch;
  }

  @Tag("allocation")
  @Test
  void warmedRegexBatchesAllocateOnlyTheirShells() {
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
