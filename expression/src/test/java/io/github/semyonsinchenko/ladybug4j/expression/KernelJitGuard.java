package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.string;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.IntStream;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;

/**
 * The child JVM of {@link KernelJitStabilityTest} (change 124.11, design D6): warms the dense loops
 * of representative kernels - INT64 and DOUBLE compares with and without nulls and a Boolean AND,
 * over {@code ALL} and {@code BITMASK} selections, in result and filter modes - and, since change
 * 135.18, their per-row loops: the same kernels over an {@code INDEXED} selection, a string
 * equality and {@code CONTAINS}, an internal-ID equality, and the fallible INT64 {@code +}, over
 * every selection form, on batches of 2000 rows, not a multiple of 64 - then runs them in steady
 * state under a flight recording, and prints one {@code DEOPT <count> <method> <reason>} line per
 * kernel or bitmap-helper method deoptimized after warm-up, one {@code AT <count> <method> <reason>
 * line <n> bci <n> <instruction> <action>} line per place those deoptimizations happened, and one
 * {@code C2 <count> <method>} line per such method compiled at the top tier.
 */
final class KernelJitGuard {

  static final int ROWS = 2000;
  static final int WARMUP_ROUNDS = 300;
  static final int STEADY_ROUNDS = 20_000;

  private KernelJitGuard() {}

  public static void main(String[] args) throws Exception {
    Path dump = Files.createTempFile("kernel-jit-guard", ".jfr");
    Instant warm;
    try (Recording recording = new Recording()) {
      recording.enable("jdk.Deoptimization").withoutStackTrace();
      recording.enable("jdk.Compilation").withThreshold(Duration.ZERO);
      recording.start();
      try (Batch all = batch(SelectionForm.ALL);
          Batch bitmask = batch(SelectionForm.BITMASK);
          Batch indexed = batch(SelectionForm.INDEXED)) {
        List<ExpressionEvaluator> results = new ArrayList<>();
        results.addAll(evaluators(all));
        results.addAll(evaluators(bitmask));
        results.addAll(evaluators(indexed));
        results.addAll(perRowEvaluators(all));
        results.addAll(perRowEvaluators(bitmask));
        results.addAll(perRowEvaluators(indexed));
        List<ExpressionEvaluator> filters = new ArrayList<>(evaluators(all));
        filters.addAll(perRowFilters(all));
        rounds(WARMUP_ROUNDS, all, results, filters);
        warm = Instant.now();
        rounds(STEADY_ROUNDS, all, results, filters);
      }
      recording.stop();
      recording.dump(dump);
    }
    Map<String, Integer> deoptimized = new TreeMap<>();
    Map<String, Integer> locations = new TreeMap<>();
    Map<String, Integer> compiled = new TreeMap<>();
    for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
      RecordedMethod method = event.getValue("method");
      if (method == null || !guarded(method.getType().getName())) {
        continue;
      }
      String name = method.getType().getName() + "::" + method.getName();
      if (event.getEventType().getName().equals("jdk.Deoptimization")
          && !event.getStartTime().isBefore(warm)) {
        String key = name + " " + event.getString("reason");
        deoptimized.merge(key, 1, Integer::sum);
        locations.merge(
            key
                + " line "
                + event.getInt("lineNumber")
                + " bci "
                + event.getInt("bci")
                + " "
                + event.getString("instruction")
                + " "
                + event.getString("action"),
            1,
            Integer::sum);
      } else if (event.getEventType().getName().equals("jdk.Compilation")
          && ((Number) event.getValue("compileLevel")).intValue() == 4) {
        compiled.merge(name, 1, Integer::sum);
      }
    }
    Files.deleteIfExists(dump);
    deoptimized.forEach((key, count) -> System.out.println("DEOPT " + count + " " + key));
    locations.forEach((key, count) -> System.out.println("AT " + count + " " + key));
    compiled.forEach((key, count) -> System.out.println("C2 " + count + " " + key));
    System.out.println("DONE");
  }

  /** Kernel classes and the bitmap helpers inlined into their dense loops. */
  static boolean guarded(String type) {
    return type.startsWith("io.github.semyonsinchenko.ladybug4j.expression.")
            && (type.endsWith("Kernel") || type.endsWith("KernelLoops"))
        || type.equals("io.github.semyonsinchenko.ladybug4j.common.vector.Validity");
  }

  private static void rounds(
      int rounds, Batch all, List<ExpressionEvaluator> results, List<ExpressionEvaluator> filters) {
    for (int round = 0; round < rounds; round++) {
      for (ExpressionEvaluator evaluator : results) {
        evaluator.evaluate();
      }
      for (ExpressionEvaluator filter : filters) {
        filter.select(all.chunk(0));
        all.chunk(0).selectAll(ROWS);
      }
    }
  }

  /** One chunk of the ten columns the evaluators read, under {@code form}. */
  private static Batch batch(SelectionForm form) {
    Batch batch = new Batch();
    int chunk = batch.addChunk(ROWS);
    var state = batch.chunk(chunk).state();
    Random random = new Random(12411);
    Long[] longs = new Long[ROWS];
    Long[] nullableLongs = new Long[ROWS];
    Boolean[] left = new Boolean[ROWS];
    Boolean[] right = new Boolean[ROWS];
    Long[] smallLongs = new Long[ROWS];
    String[] strings = new String[ROWS];
    long[] tableIds = new long[ROWS];
    long[] offsets = new long[ROWS];
    long[] otherOffsets = new long[ROWS];
    ValueVector doubles =
        ValueVector.allocate(
            VectorLayout.fixedWidth(8, true), ROWS, state, batch.governor, batch.scope);
    ValueVector nullableDoubles =
        ValueVector.allocate(
            VectorLayout.fixedWidth(8, true), ROWS, state, batch.governor, batch.scope);
    for (int i = 0; i < ROWS; i++) {
      longs[i] = random.nextLong();
      nullableLongs[i] = i % 10 == 3 ? null : random.nextLong();
      left[i] = i % 10 == 5 ? null : random.nextBoolean();
      right[i] = random.nextBoolean();
      smallLongs[i] = i % 10 == 1 ? null : (long) random.nextInt(1_000_000);
      strings[i] =
          i % 10 == 9
              ? null
              : "value " + random.nextInt(40) + (random.nextBoolean() ? " past twelve bytes" : "");
      tableIds[i] = random.nextInt(3);
      offsets[i] = random.nextInt(50);
      otherOffsets[i] = random.nextInt(50);
      doubles.setDouble(i, random.nextGaussian());
      if (i % 10 == 7) {
        nullableDoubles.setNull(i);
      } else {
        nullableDoubles.setDouble(i, random.nextGaussian());
      }
    }
    doubles.setBaseAndCount(0, ROWS);
    nullableDoubles.setBaseAndCount(0, ROWS);
    batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, longs));
    batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, nullableLongs));
    batch.add(chunk, doubles);
    batch.add(chunk, nullableDoubles);
    batch.add(chunk, TestVectors.bools(state, batch.governor, batch.scope, left));
    batch.add(chunk, TestVectors.bools(state, batch.governor, batch.scope, right));
    batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, smallLongs));
    batch.add(chunk, TestVectors.strings(state, batch.governor, batch.scope, strings));
    batch.add(chunk, TestVectors.ids(state, batch.governor, batch.scope, tableIds, offsets));
    batch.add(chunk, TestVectors.ids(state, batch.governor, batch.scope, tableIds, otherOffsets));
    int[] positions = IntStream.range(0, ROWS).filter(i -> i % 5 != 2).toArray();
    batch.select(chunk, form, positions, ROWS);
    return batch;
  }

  private static List<ExpressionEvaluator> evaluators(Batch batch) {
    return List.of(
        batch.evaluator(
            call("LESS_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 0L))),
        batch.evaluator(
            call("LESS_THAN", ref(LogicalTypeId.INT64, 0, 1), literal(LogicalTypeId.INT64, 0L))),
        batch.evaluator(
            call("LESS_THAN", ref(LogicalTypeId.DOUBLE, 0, 2), literal(LogicalTypeId.DOUBLE, 0.5))),
        batch.evaluator(
            call("LESS_THAN", ref(LogicalTypeId.DOUBLE, 0, 3), literal(LogicalTypeId.DOUBLE, 0.5))),
        batch.evaluator(call("AND", ref(LogicalTypeId.BOOL, 0, 4), ref(LogicalTypeId.BOOL, 0, 5))));
  }

  /**
   * The per-row loops of change 135.18: kernels without dense loops - a string equality and {@code
   * CONTAINS}, an internal-ID equality - and the fallible INT64 {@code +}, which runs its per-row
   * loop for every batch with nulls or a sparse selection.
   */
  private static List<ExpressionEvaluator> perRowEvaluators(Batch batch) {
    List<ExpressionEvaluator> evaluators = new ArrayList<>(perRowFilters(batch));
    evaluators.add(
        batch.evaluator(
            call("+", ref(LogicalTypeId.INT64, 0, 6), literal(LogicalTypeId.INT64, 7L))));
    return evaluators;
  }

  /** The Boolean per-row kernels, which also run as filters. */
  private static List<ExpressionEvaluator> perRowFilters(Batch batch) {
    return List.of(
        batch.evaluator(call("EQUALS", ref(LogicalTypeId.STRING, 0, 7), string("value 3"))),
        batch.evaluator(call("CONTAINS", ref(LogicalTypeId.STRING, 0, 7), string("past"))),
        batch.evaluator(
            call(
                "EQUALS",
                ref(LogicalTypeId.INTERNAL_ID, 0, 8),
                ref(LogicalTypeId.INTERNAL_ID, 0, 9))));
  }
}
