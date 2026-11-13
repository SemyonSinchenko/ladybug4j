package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The worker protocol of design D4 of change 102, run in this JVM over the committed {@code
 * benchmark-small-db} fixture: cold timings, warm-up stability, measured run bounds, the
 * correctness gate, code generation facts, and unsupported and failing queries.
 */
@Timeout(120)
class BenchmarkWorkerTest {

  static final String FILTER = "MATCH (p:Person) WHERE p.ID > 10 RETURN p.ID, p.firstName";
  static final String ELIGIBLE =
      "MATCH (p:Person) WHERE p.ID > 10 AND p.firstName < \"M\""
          + " AND p.birthday > DATE(\"2001-01-01\") RETURN p.ID";

  /** A query that fails at prepare with an unsupported-feature diagnostic. */
  static final String UNSUPPORTED = "UNWIND [1, 2] AS x RETURN x";

  static Path database() {
    return Path.of(System.getProperty("ladybug4j.rootDir"))
        .resolve("fixtures/native-v49/optimizer/benchmark-small-db");
  }

  static WorkerSpec spec(
      String cypher,
      CodegenOptions.Mode mode,
      Duration warmupMin,
      Duration warmupMax,
      double spread,
      int runs,
      Duration measureMax) {
    return new WorkerSpec(
        0,
        "q",
        cypher,
        Map.of(),
        mode,
        0,
        database(),
        2,
        0,
        0,
        false,
        true,
        warmupMin,
        warmupMax,
        3,
        spread,
        runs,
        measureMax,
        null);
  }

  static WorkerSpec quick(String cypher, CodegenOptions.Mode mode) {
    return spec(
        cypher, mode, Duration.ZERO, Duration.ofMillis(300), 1000, 3, Duration.ofSeconds(10));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    return (Map<String, Object>) value;
  }

  private static long number(Object value) {
    return ((Number) value).longValue();
  }

  @Test
  void coldPartsSumToTheTotal() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(quick(FILTER, CodegenOptions.Mode.INTERPRETED), null);
    assertEquals("ok", outcome.get("status"), String.valueOf(outcome.get("message")));
    Map<String, Object> cold = map(outcome.get("cold"));
    long open = number(cold.get("openNanos"));
    long prepare = number(cold.get("prepareNanos"));
    long first = number(cold.get("firstExecutionNanos"));
    assertTrue(open >= 0 && prepare >= 0 && first >= 0, cold.toString());
    assertEquals(open + prepare + first, number(cold.get("totalNanos")));
    assertTrue(number(outcome.get("rows")) > 0);
    assertEquals(List.of("INT64", "STRING"), outcome.get("columnTypes"));
    assertEquals(16, ((String) outcome.get("checksum")).length());
    assertTrue(outcome.get("orderStable") instanceof Boolean);
  }

  @Test
  void memoryFactsCoverTheMeasuredRuns() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(quick(FILTER, CodegenOptions.Mode.INTERPRETED), null);
    Map<String, Object> memory = map(outcome.get("memory"));
    assertTrue(number(memory.get("peakRssBytes")) > 0, memory.toString());
    assertTrue(number(memory.get("heapAllocatedBytesPerExecution")) >= 0, memory.toString());
    assertTrue(number(memory.get("gcCount")) >= 0, memory.toString());
    assertTrue(number(memory.get("gcTimeMillis")) >= 0, memory.toString());
    assertTrue(number(memory.get("nativeReservedBytes")) >= 0, memory.toString());
    assertTrue(number(memory.get("ownersPerExecution")) > 0, memory.toString());
    assertTrue(number(memory.get("arenaClosesPerExecution")) > 0, memory.toString());
    Map<String, Object> facts = map(memory.get("region"));
    assertTrue(number(facts.get("chunksPerExecution")) > 0, memory.toString());
    Map<String, Object> fallbacks = map(facts.get("fallbacksPerExecution"));
    long excluded =
        number(fallbacks.get("size"))
            + number(fallbacks.get("growth"))
            + number(fallbacks.get("cap"))
            + number(fallbacks.get("limit"));
    assertEquals(1 + excluded, number(memory.get("arenaClosesPerExecution")), memory.toString());
  }

  @Test
  void anArenaPerOwnerReportsNoRegion() {
    WorkerSpec quick = quick(FILTER, CodegenOptions.Mode.INTERPRETED);
    WorkerSpec owners =
        new WorkerSpec(
            quick.queryIndex(),
            quick.name(),
            quick.cypher(),
            quick.parameters(),
            quick.mode(),
            quick.fork(),
            quick.database(),
            quick.threads(),
            quick.memoryBudgetBytes(),
            quick.queryMemoryLimitBytes(),
            quick.oneWorkerPerPipeline(),
            false,
            quick.warmupMin(),
            quick.warmupMax(),
            quick.window(),
            quick.spread(),
            quick.runs(),
            quick.measureMax(),
            null);
    Map<String, Object> outcome = BenchmarkWorker.run(owners, null);
    assertEquals("ok", outcome.get("status"), String.valueOf(outcome.get("message")));
    Map<String, Object> memory = map(outcome.get("memory"));
    assertNull(memory.get("region"), memory.toString());
    assertTrue(number(memory.get("arenaClosesPerExecution")) > 0, memory.toString());
  }

  @Test
  void theWorkerOpensTheDatabaseWithTheSmallerOfLimitAndBudget() {
    DatabaseOptions below =
        BenchmarkWorker.databaseOptions(
            CodegenOptions.Mode.INTERPRETED, 2, false, false, 1L << 30, 512L << 20);
    try (Database database = Database.open(database(), below)) {
      assertEquals(512L << 20, database.memoryStatus().queryLimitBytes());
    }
    DatabaseOptions above =
        BenchmarkWorker.databaseOptions(
            CodegenOptions.Mode.INTERPRETED, 2, false, false, 4L << 30, 8L << 30);
    try (Database database = Database.open(database(), above)) {
      assertEquals(4L << 30, database.memoryStatus().queryLimitBytes());
    }
    DatabaseOptions unlimited =
        BenchmarkWorker.databaseOptions(
            CodegenOptions.Mode.INTERPRETED, 2, false, false, 1L << 30, 0);
    try (Database database = Database.open(database(), unlimited)) {
      assertEquals(1L << 30, database.memoryStatus().queryLimitBytes());
    }
  }

  @Test
  void aRecordedForkWritesItsFlightRecording(@TempDir Path directory) throws Exception {
    WorkerSpec quick = quick(FILTER, CodegenOptions.Mode.INTERPRETED);
    Path file = directory.resolve("q-interpreted-f1.jfr");
    WorkerSpec recorded =
        new WorkerSpec(
            quick.queryIndex(),
            quick.name(),
            quick.cypher(),
            quick.parameters(),
            quick.mode(),
            quick.fork(),
            quick.database(),
            quick.threads(),
            quick.memoryBudgetBytes(),
            quick.queryMemoryLimitBytes(),
            quick.oneWorkerPerPipeline(),
            quick.executionRegion(),
            quick.warmupMin(),
            quick.warmupMax(),
            quick.window(),
            quick.spread(),
            quick.runs(),
            quick.measureMax(),
            file);
    Map<String, Object> outcome = BenchmarkWorker.run(recorded, null);
    assertEquals("ok", outcome.get("status"), String.valueOf(outcome.get("message")));
    boolean queryEvent = false;
    for (RecordedEvent event : RecordingFile.readAllEvents(file)) {
      queryEvent |= event.getEventType().getName().equals("ladybug4j.Query");
    }
    assertTrue(queryEvent, "the recording holds the project's query events");
  }

  @Test
  void warmupEndsStableWithALargeSpreadBound() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(
            spec(
                FILTER,
                CodegenOptions.Mode.INTERPRETED,
                Duration.ofMillis(50),
                Duration.ofSeconds(30),
                1000,
                2,
                Duration.ofSeconds(10)),
            null);
    Map<String, Object> warmup = map(outcome.get("warmup"));
    assertEquals(Boolean.TRUE, warmup.get("stable"));
    assertTrue(number(warmup.get("runs")) >= 3, warmup.toString());
    assertTrue(number(warmup.get("nanos")) >= Duration.ofMillis(50).toNanos(), warmup.toString());
    assertTrue(number(warmup.get("nanos")) < Duration.ofSeconds(30).toNanos(), warmup.toString());
  }

  @Test
  void warmupEndsUnstableAtTheMaximumWithAZeroBound() {
    Duration max = Duration.ofMillis(400);
    Map<String, Object> outcome =
        BenchmarkWorker.run(
            spec(
                FILTER,
                CodegenOptions.Mode.INTERPRETED,
                Duration.ZERO,
                max,
                0,
                2,
                Duration.ofSeconds(10)),
            null);
    Map<String, Object> warmup = map(outcome.get("warmup"));
    assertEquals(Boolean.FALSE, warmup.get("stable"));
    assertTrue(number(warmup.get("nanos")) >= max.toNanos(), warmup.toString());
    assertEquals("ok", outcome.get("status"));
    assertEquals(2, ((List<?>) outcome.get("measuredNanos")).size(), "measurement still runs");
    assertNotNull(outcome.get("cold"));
  }

  @Test
  void measuredRunsObeyTheRunCountAndTheMaximumTime() {
    Map<String, Object> byCount =
        BenchmarkWorker.run(
            spec(
                FILTER,
                CodegenOptions.Mode.INTERPRETED,
                Duration.ZERO,
                Duration.ofMillis(100),
                1000,
                7,
                Duration.ofSeconds(30)),
            null);
    assertEquals(7, ((List<?>) byCount.get("measuredNanos")).size());
    Map<String, Object> byTime =
        BenchmarkWorker.run(
            spec(
                FILTER,
                CodegenOptions.Mode.INTERPRETED,
                Duration.ZERO,
                Duration.ofMillis(100),
                1000,
                1_000_000,
                Duration.ofMillis(1)),
            null);
    List<?> times = (List<?>) byTime.get("measuredNanos");
    assertTrue(times.size() >= 1 && times.size() < 1_000_000, "runs: " + times.size());
  }

  @Test
  void aDifferingExecutionIsAMismatchWithoutStatistics() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(
            quick(FILTER, CodegenOptions.Mode.INTERPRETED),
            null,
            (execution, rows) -> execution == 4 ? rows - 1 : rows);
    assertEquals("mismatch", outcome.get("status"));
    assertNull(outcome.get("measuredNanos"));
    assertTrue(((String) outcome.get("message")).contains("execution 4"), outcome.toString());
  }

  @Test
  void codegenFactsOfInterpretedThenEager() {
    // Interpreted first, so no generated class from the eager run is compiled by C2 in its window.
    Map<String, Object> interpreted =
        BenchmarkWorker.run(quick(ELIGIBLE, CodegenOptions.Mode.INTERPRETED), null);
    assertEquals("ok", interpreted.get("status"), String.valueOf(interpreted.get("message")));
    Map<String, Object> codegen = map(interpreted.get("codegen"));
    for (String phase : List.of("cold", "warmup", "measured")) {
      Map<String, Object> facts = map(codegen.get(phase));
      assertEquals(List.of(), facts.get("generatedRegions"), phase);
      assertEquals(0L, number(facts.get("compileNanos")), phase);
      assertEquals(
          0L,
          number(facts.get("cacheHits"))
              + number(facts.get("cacheMisses"))
              + number(facts.get("cacheTimeouts")),
          phase);
      assertEquals(0L, number(map(interpreted.get("c2")).get(phase)), phase);
    }
    assertNull(map(interpreted.get("c2")).get("firstNanosFromForkStart"));

    Map<String, Object> eager =
        BenchmarkWorker.run(quick(ELIGIBLE, CodegenOptions.Mode.EAGER), null);
    assertEquals("ok", eager.get("status"), String.valueOf(eager.get("message")));
    Map<String, Object> cold = map(map(eager.get("codegen")).get("cold"));
    assertFalse(((List<?>) cold.get("generatedRegions")).isEmpty(), cold.toString());
    assertTrue(number(cold.get("compileNanos")) > 0, cold.toString());
    assertEquals(1L, number(cold.get("cacheMisses")), cold.toString());
    assertEquals(interpreted.get("unorderedChecksum"), eager.get("unorderedChecksum"));
  }

  @Test
  void anUnsupportedQueryReportsItsDiagnosticWithoutTiming() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(quick(UNSUPPORTED, CodegenOptions.Mode.INTERPRETED), null);
    assertEquals("unsupported", outcome.get("status"));
    assertEquals("LBJ-parser-unsupported-clauses", outcome.get("diagnosticId"));
    assertNull(outcome.get("cold"));
    assertNull(outcome.get("measuredNanos"));
  }

  @Test
  void anotherFailureIsFailedWithItsMessage() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(
            quick("MATCH (p:Person RETURN p", CodegenOptions.Mode.INTERPRETED), null);
    assertEquals("failed", outcome.get("status"));
    assertNull(outcome.get("diagnosticId"));
    assertNotNull(outcome.get("message"));
    assertNull(outcome.get("measuredNanos"));
  }
}
