package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class EvaluatorLifecycleTest {

  @Test
  void aFunctionOverAnUnflatInputSharesItsState() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(8);
      batch.add(
          chunk,
          TestVectors.int64(
              batch.chunk(chunk).state(), batch.governor, batch.scope, 1L, 5L, null, 3L));
      batch.chunk(chunk).selectAll(4);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              call(
                  "GREATER_THAN",
                  ref(LogicalTypeId.INT64, chunk, 0),
                  literal(LogicalTypeId.INT64, 2L)));
      assertFalse(evaluator.isResultFlat());
      assertSame(batch.chunk(chunk).state(), evaluator.resultVector().state());
      evaluator.evaluate();
      ValueVector result = evaluator.resultVector();
      assertFalse(result.getBoolean(0));
      assertTrue(result.getBoolean(1));
      assertTrue(result.isNull(2));
      assertTrue(result.getBoolean(3));
    }
  }

  @Test
  void aFunctionOverOnlyFlatInputsOwnsAOneRowFlatResult() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(8);
      batch.add(
          chunk,
          TestVectors.int64(batch.chunk(chunk).state(), batch.governor, batch.scope, 1L, 5L, 9L));
      batch.chunk(chunk).setFlatSingleValue(2);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              call(
                  "LESS_THAN",
                  ref(LogicalTypeId.INT64, chunk, 0),
                  literal(LogicalTypeId.INT64, 10L)));
      assertTrue(evaluator.isResultFlat());
      assertEquals(1, evaluator.resultVector().capacity());
      evaluator.evaluate();
      assertTrue(evaluator.resultVector().getBoolean(0));
      assertTrue(evaluator.select(batch.chunk(chunk)));
      ExpressionEvaluator constant =
          batch.evaluator(
              call("EQUALS", literal(LogicalTypeId.INT64, 1L), literal(LogicalTypeId.INT64, 2L)));
      assertTrue(constant.isResultFlat());
      assertFalse(constant.select(batch.chunk(chunk)));
    }
  }

  @Test
  void unflatInputsOfTwoDomainsAreRejectedAtCreation() {
    try (Batch batch = new Batch()) {
      int first = batch.addChunk(4);
      int second = batch.addChunk(4);
      batch.add(
          first, TestVectors.int64(batch.chunk(first).state(), batch.governor, batch.scope, 1L));
      batch.add(
          second, TestVectors.int64(batch.chunk(second).state(), batch.governor, batch.scope, 1L));
      long before = batch.ownersAllocated();
      IllegalStateException failure =
          assertThrows(
              IllegalStateException.class,
              () ->
                  batch.evaluator(
                      call(
                          "AND",
                          call(
                              "EQUALS",
                              ref(LogicalTypeId.INT64, first, 0),
                              literal(LogicalTypeId.INT64, 1L)),
                          call(
                              "EQUALS",
                              ref(LogicalTypeId.INT64, second, 0),
                              literal(LogicalTypeId.INT64, 1L)))));
      assertTrue(failure.getMessage().contains("two factorization domains"), failure.getMessage());
      assertTrue(failure.getMessage().contains("AND("), failure.getMessage());
      // The children created before the failure were closed; their owners stay with the scope.
      assertTrue(batch.ownersAllocated() > before);
    }
  }

  @Test
  void aParameterIsAFlatLiteralOfItsExecutionsValue() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(8);
      batch.add(
          chunk,
          TestVectors.int64(batch.chunk(chunk).state(), batch.governor, batch.scope, 1L, 5L, 3L));
      batch.chunk(chunk).selectAll(3);
      ExpressionDescription greater =
          call(
              "GREATER_THAN",
              ref(LogicalTypeId.INT64, chunk, 0),
              new ExpressionDescription.Parameter(
                  io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.INT64,
                  0,
                  Descriptions.source("$min")));
      for (long min : new long[] {2L, 4L}) {
        try (ExpressionEvaluator evaluator =
            ExpressionEvaluators.create(
                greater,
                batch.chunks,
                ExecutionParameters.of(new Object[] {min}),
                batch.governor,
                batch.scope)) {
          evaluator.evaluate();
          ValueVector result = evaluator.resultVector();
          assertFalse(result.getBoolean(0));
          assertTrue(result.getBoolean(1));
          assertEquals(min < 3L, result.getBoolean(2));
        }
      }
      assertThrows(
          IllegalStateException.class,
          () -> ExpressionEvaluators.create(greater, batch.chunks, batch.governor, batch.scope));
    }
  }

  @Test
  void evaluatorsCloseOnceAfterSuccessFailureOrNoEvaluation() {
    Batch batch = new Batch();
    int chunk = batch.addChunk(4);
    batch.add(
        chunk,
        TestVectors.strings(
            batch.chunk(chunk).state(), batch.governor, batch.scope, "2020-01-01", "bad"));
    batch.chunk(chunk).selectAll(2);
    ExpressionDescription toDate =
        call(
            "EQUALS",
            call("TO_DATE", ref(LogicalTypeId.STRING, chunk, 0)),
            literal(LogicalTypeId.DATE, 18262));
    ExpressionEvaluator succeeded =
        ExpressionEvaluators.create(
            call("CONTAINS", ref(LogicalTypeId.STRING, chunk, 0), string("0")),
            batch.chunks,
            batch.governor,
            batch.scope);
    succeeded.evaluate();
    ExpressionEvaluator failed =
        ExpressionEvaluators.create(toDate, batch.chunks, batch.governor, batch.scope);
    assertThrows(ExpressionEvaluationException.class, failed::evaluate);
    assertEquals(0, failed.resultVector().count());
    ExpressionEvaluator unused =
        ExpressionEvaluators.create(toDate, batch.chunks, batch.governor, batch.scope);
    for (ExpressionEvaluator evaluator : List.of(succeeded, failed, unused)) {
      evaluator.close();
      evaluator.close();
    }
    batch.close();
    assertEquals(0, batch.governor.outstandingBytes());
  }

  @Test
  @Timeout(60)
  void workersEvaluateOneSharedDescriptionIndependently() throws Exception {
    ExpressionDescription description =
        call(
            "AND",
            call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 10L)),
            call("CONTAINS", ref(LogicalTypeId.STRING, 0, 1), string("a")));
    ExecutorService workers = Executors.newFixedThreadPool(2);
    try {
      List<Future<Integer>> results = new ArrayList<>();
      for (int worker = 0; worker < 2; worker++) {
        int seed = worker;
        results.add(workers.submit(() -> passingRows(description, seed)));
      }
      assertEquals(passingRows(description, 0), results.get(0).get(30, TimeUnit.SECONDS));
      assertEquals(passingRows(description, 1), results.get(1).get(30, TimeUnit.SECONDS));
    } finally {
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  /** Filters 200 batches of a worker's own chunk; the number of passing rows over all batches. */
  private static int passingRows(ExpressionDescription description, int seed) {
    int passing = 0;
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(64);
      Long[] numbers = new Long[64];
      String[] strings = new String[64];
      for (int i = 0; i < 64; i++) {
        numbers[i] = (long) ((i * 7 + seed * 13) % 40);
        strings[i] = (i + seed) % 3 == 0 ? "abc" : "xyz";
      }
      batch.add(
          chunk,
          TestVectors.int64(batch.chunk(chunk).state(), batch.governor, batch.scope, numbers));
      batch.add(
          chunk,
          TestVectors.strings(batch.chunk(chunk).state(), batch.governor, batch.scope, strings));
      ExpressionEvaluator evaluator = batch.evaluator(description);
      for (int round = 0; round < 200; round++) {
        batch.chunk(chunk).selectAll(64);
        if (evaluator.select(batch.chunk(chunk))) {
          passing += (int) batch.chunk(chunk).state().selection().selectedCount();
        }
      }
    }
    return passing;
  }
}
