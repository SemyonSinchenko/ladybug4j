package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.memory.ArenaReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.ExecutionRegion;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.TemporalAdjacencyOptions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The worker protocol, run in this JVM over the committed {@code benchmark-small-db} fixture: cold
 * timings, warm-up stability, measured run bounds, the correctness gate, code generation facts, and
 * unsupported and failing queries.
 */
@Timeout(120)
class BenchmarkWorkerTest {

  static final String FILTER = "MATCH (p:Person) WHERE p.ID > 10 RETURN p.ID, p.firstName";
  static final String ELIGIBLE =
      "MATCH (p:Person) WHERE p.ID > 10 AND p.firstName < \"M\""
          + " AND p.birthday > DATE(\"2001-01-01\") RETURN p.ID";

  /** A query that fails at prepare with an unsupported-feature diagnostic. */
  static final String UNSUPPORTED = "MATCH (a) SET a.x = 1 RETURN a";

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
        Duration.ZERO,
        measureMax,
        null,
        Map.of(),
        false,
        0);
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

  /**
   * A query that adaptive re-planning splits after its one-row {@code collect} part: the plan an
   * execution runs is the re-planned rest, with fewer operators than the statement's plan.
   */
  static final String SPLIT =
      "MATCH (p:Person) WHERE p.ID > 10 WITH collect(p.ID) AS ids"
          + " UNWIND ids AS i MATCH (q:Person) WHERE q.ID = i RETURN q.firstName";

  @Test
  void aReplannedExecutionReadsTheProfileOfThePlanItRan() {
    for (CodegenOptions.Mode mode :
        List.of(CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER)) {
      Map<String, Object> outcome = BenchmarkWorker.run(quick(SPLIT, mode), null);
      assertEquals("ok", outcome.get("status"), mode + ": " + outcome.get("message"));
      assertTrue(number(outcome.get("rows")) > 0, outcome.toString());
    }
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
    // Spilling is off in the default options, so nothing spills.
    Map<String, Object> spill = map(memory.get("spillPerExecution"));
    assertEquals(0, number(spill.get("spilledBytes")), memory.toString());
    assertEquals(0, number(spill.get("readBackBytes")), memory.toString());
    assertEquals(0.0, ((Number) spill.get("probePasses")).doubleValue(), memory.toString());
    Map<String, Object> facts = map(memory.get("region"));
    assertTrue(number(facts.get("chunksPerExecution")) > 0, memory.toString());
    Map<String, Object> fallbacks = map(facts.get("fallbacksPerExecution"));
    long excluded =
        number(fallbacks.get("size"))
            + number(fallbacks.get("cap"))
            + number(fallbacks.get("limit"));
    assertEquals(1 + excluded, number(memory.get("arenaClosesPerExecution")), memory.toString());
    // The census counts every lifetime: the query's own closes are its EXECUTION entries.
    double queryCloses = 0;
    double regionCloses = 0;
    for (Object item : (List<?>) memory.get("arenaCensusPerExecution")) {
      Map<String, Object> entry = map(item);
      double closed = ((Number) entry.get("closed")).doubleValue();
      if (entry.get("pool").equals("EXECUTION") && entry.get("holderKind").equals("query")) {
        queryCloses += closed;
      }
      if (entry.get("reason").equals("EXECUTION_REGION")) {
        assertNull(entry.get("purpose"), entry.toString());
        regionCloses += closed;
      }
    }
    assertEquals(1.0, regionCloses, memory.toString());
    assertEquals(
        (double) number(memory.get("arenaClosesPerExecution")), queryCloses, memory.toString());
  }

  @Test
  void theArenaCensusIsTheDifferenceOverTheMeasuredRuns() {
    List<MemoryStatus.ArenaCount> before =
        List.of(
            new MemoryStatus.ArenaCount(
                MemoryPool.EXECUTION, "query", ArenaReason.EXECUTION_REGION, null, 4, 4),
            new MemoryStatus.ArenaCount(
                MemoryPool.PAGE_CACHE, "page cache", ArenaReason.OWNER, MemoryPurpose.DATA, 2, 2));
    List<MemoryStatus.ArenaCount> after =
        List.of(
            new MemoryStatus.ArenaCount(
                MemoryPool.EXECUTION, "query", ArenaReason.EXECUTION_REGION, null, 8, 8),
            new MemoryStatus.ArenaCount(
                MemoryPool.CLIENT_RESULTS,
                "result",
                ArenaReason.OWNER_GROWN,
                MemoryPurpose.SCRATCH,
                6,
                6),
            new MemoryStatus.ArenaCount(
                MemoryPool.PAGE_CACHE, "page cache", ArenaReason.OWNER, MemoryPurpose.DATA, 2, 2));
    List<Object> census = BenchmarkWorker.arenaCensus(before, after, 2);
    assertEquals(2, census.size(), census.toString());
    Map<String, Object> region = map(census.get(0));
    assertEquals("EXECUTION_REGION", region.get("reason"));
    assertNull(region.get("purpose"));
    assertEquals(2.0, region.get("closed"));
    Map<String, Object> results = map(census.get(1));
    assertEquals("CLIENT_RESULTS", results.get("pool"));
    assertEquals("result", results.get("holderKind"));
    assertEquals("SCRATCH", results.get("purpose"));
    assertEquals(3.0, results.get("opened"));
    assertEquals(3.0, results.get("closed"));
  }

  @Test
  void theSeriesListsEveryWarmupAndMeasuredExecution() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(quick(FILTER, CodegenOptions.Mode.INTERPRETED), null);
    long warmupRuns = number(map(outcome.get("warmup")).get("runs"));
    List<?> measured = (List<?>) outcome.get("measuredNanos");
    Map<String, Object> series = map(outcome.get("series"));
    assertEquals(warmupRuns + measured.size(), number(series.get("executions")));
    assertEquals(warmupRuns, number(series.get("warmupExecutions")));
    List<?> nanos = (List<?>) series.get("nanos");
    assertEquals(measured, nanos.subList((int) warmupRuns, nanos.size()), "measured times last");
    Map<String, Object> window = map(outcome.get("measuredWindow"));
    long windowStart = number(window.get("startEpochMillis"));
    assertTrue(windowStart > 0, "the measured window has a wall-clock start");
    assertTrue(number(window.get("endEpochMillis")) >= windowStart, "and ends after it");
  }

  @Test
  void theColdAndFirstMeasuredProfilesAreKept() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(quick(FILTER, CodegenOptions.Mode.INTERPRETED), null);
    List<?> profiles = (List<?>) outcome.get("profiles");
    assertEquals(2, profiles.size(), String.valueOf(profiles));
    assertEquals("cold", map(profiles.get(0)).get("run"));
    assertEquals("measured", map(profiles.get(1)).get("run"));
    assertTrue(
        String.valueOf(map(profiles.get(1)).get("profile")).contains("SCAN_NODE_TABLE"),
        "the profile is rendered over the plan");
  }

  @Test
  void aSeriesKeepsTheProfilesOfRunsOneFiveTwentyAndTheLast() {
    WorkerSpec base = quick(FILTER, CodegenOptions.Mode.INTERPRETED);
    WorkerSpec series =
        new WorkerSpec(
            base.queryIndex(),
            base.name(),
            base.cypher(),
            base.parameters(),
            base.mode(),
            base.fork(),
            base.database(),
            base.threads(),
            base.memoryBudgetBytes(),
            base.queryMemoryLimitBytes(),
            base.oneWorkerPerPipeline(),
            base.executionRegion(),
            base.warmupMin(),
            base.warmupMax(),
            base.window(),
            base.spread(),
            base.runs(),
            base.measureMin(),
            base.measureMax(),
            base.recording(),
            base.engineOptions(),
            base.coldOnly(),
            22);
    Map<String, Object> outcome = BenchmarkWorker.run(series, null);
    List<Object> runs = new java.util.ArrayList<>();
    for (Object profile : (List<?>) outcome.get("profiles")) {
      runs.add(map(profile).get("run"));
    }
    assertEquals(List.of("cold", "run-1", "run-5", "run-20", "run-22"), runs);
    List<?> starts = (List<?>) map(outcome.get("series")).get("startNanosFromForkStart");
    assertEquals(22, starts.size(), "one start per run of the series");
    assertTrue(number(starts.get(0)) > 0 && number(starts.get(21)) > number(starts.get(0)));
  }

  @Test
  void anEagerForkListsItsRegionCompilesAndStageMethodCompilations() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(quick(FILTER, CodegenOptions.Mode.EAGER), null);
    Map<String, Object> c2 = map(outcome.get("c2"));
    List<?> regions = (List<?>) c2.get("regionCompiles");
    assertFalse(regions.isEmpty(), "eager compiles at least one region");
    assertTrue(number(map(regions.getFirst()).get("classBytes")) > 0);
    for (Object method : (List<?>) c2.get("stageMethods")) {
      assertTrue(number(map(method).get("endNanosFromForkStart")) > 0, method.toString());
      // The engine's stage-method event gives each compiled generated method its bytecode length.
      assertTrue(number(map(method).get("bytecodeBytes")) > 0, method.toString());
    }
  }

  @Test
  void processFactsCoverTheForkAndTheMeasuredRuns() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(quick(FILTER, CodegenOptions.Mode.INTERPRETED), null);
    Map<String, Object> process = map(outcome.get("process"));
    assertTrue(number(process.get("peakThreads")) > 0, process.toString());
    assertTrue(number(process.get("safepoints")) >= 0, process.toString());
    assertTrue(number(process.get("safepointNanos")) >= 0, process.toString());
    Map<String, Object> measured = map(process.get("measured"));
    assertTrue(number(measured.get("safepoints")) <= number(process.get("safepoints")));
    if (Files.isDirectory(ProcessFacts.PROC_TASKS)) {
      // Switches are summed per live thread, so a thread that ended after the measured runs may
      // leave the measured sum above the fork's; page faults are process-wide and monotonic.
      for (String counter : List.of("voluntaryContextSwitches", "involuntaryContextSwitches")) {
        assertTrue(number(process.get(counter)) >= 0, counter);
        assertTrue(number(measured.get(counter)) >= 0, counter);
      }
      for (String counter : List.of("minorPageFaults", "majorPageFaults")) {
        assertTrue(number(process.get(counter)) >= 0, counter);
        assertTrue(number(measured.get(counter)) <= number(process.get(counter)), counter);
      }
      assertTrue(number(process.get("minorPageFaults")) > 0, process.toString());
      assertTrue(number(process.get("threadsRead")) > 1, "the engine's threads too: " + process);
    }
  }

  @Test
  void jitFactsListTheForksCompilations() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(quick(FILTER, CodegenOptions.Mode.INTERPRETED), null);
    Map<String, Object> jit = map(outcome.get("jit"));
    assertEquals(
        List.of(
            "deoptimizationCount",
            "deoptimizations",
            "compilations",
            "failureCount",
            "failures",
            "recompilationStorm"),
        List.copyOf(jit.keySet()));
    List<?> compilations = (List<?>) jit.get("compilations");
    assertFalse(compilations.isEmpty(), jit.toString());
    assertTrue(compilations.size() <= JitFacts.LISTED);
    Map<String, Object> top = map(compilations.getFirst());
    assertTrue(((String) top.get("method")).contains("::"), top.toString());
    assertTrue(number(top.get("count")) >= number(top.get("topTierCount")));
    assertTrue(number(jit.get("deoptimizationCount")) >= 0);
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
            quick.measureMin(),
            quick.measureMax(),
            null,
            Map.of(),
            false,
            0);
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
            CodegenOptions.Mode.INTERPRETED, 2, false, false, 1L << 30, 512L << 20, Map.of());
    try (Database database = Database.open(database(), below)) {
      assertEquals(512L << 20, database.memoryStatus().queryLimitBytes());
    }
    DatabaseOptions above =
        BenchmarkWorker.databaseOptions(
            CodegenOptions.Mode.INTERPRETED, 2, false, false, 4L << 30, 8L << 30, Map.of());
    try (Database database = Database.open(database(), above)) {
      assertEquals(4L << 30, database.memoryStatus().queryLimitBytes());
    }
    DatabaseOptions unlimited =
        BenchmarkWorker.databaseOptions(
            CodegenOptions.Mode.INTERPRETED, 2, false, false, 1L << 30, 0, Map.of());
    try (Database database = Database.open(database(), unlimited)) {
      assertEquals(1L << 30, database.memoryStatus().queryLimitBytes());
    }
  }

  @Test
  void anEngineOptionReachesTheDatabaseOptions() {
    DatabaseOptions options =
        BenchmarkWorker.databaseOptions(
            CodegenOptions.Mode.ADAPTIVE,
            2,
            false,
            true,
            1L << 30,
            0,
            Map.of(
                "region.chunkBytes",
                "1048576",
                "codegen.adaptiveTimeBudgetMillis",
                "50",
                "scheduler.rowsPerWorker",
                "8",
                "scheduler.splitEveryNodeTable",
                "true",
                "execution.vectorCapacity",
                "4096",
                "join.vectorIdHash",
                String.valueOf(!VectorHashFunctions.VECTOR_ID_HASH_DEFAULT)));
    assertEquals(1L << 20, options.execution().regionSettings().chunkBytes());
    assertEquals(!VectorHashFunctions.VECTOR_ID_HASH_DEFAULT, options.execution().vectorIdHash());
    // The default size threshold and cap of the effective limit, here the 1 GiB budget.
    ExecutionRegion.Settings defaults = ExecutionRegion.Settings.defaults(1L << 30);
    assertEquals(
        defaults.sizeThresholdBytes(), options.execution().regionSettings().sizeThresholdBytes());
    assertEquals(defaults.capBytes(), options.execution().regionSettings().capBytes());
    assertEquals(java.time.Duration.ofMillis(50), options.codegen().adaptiveTimeBudget());
    assertEquals(8, options.execution().rowsPerWorker());
    assertTrue(options.execution().splitEveryNodeTable());
    assertEquals(4096, options.execution().vectorCapacity());
    assertEquals(2, options.execution().maxThreads(), "applied after the thread count");
    Map<String, Object> outcome =
        BenchmarkWorker.run(
            withEngineOptions(
                quick(FILTER, CodegenOptions.Mode.INTERPRETED),
                Map.of("region.chunkBytes", "1048576")),
            null);
    assertEquals("ok", outcome.get("status"), String.valueOf(outcome.get("message")));
  }

  @Test
  void theTemporalAdjacencyOptionReachesTheDatabaseOptions() {
    Map<String, TemporalAdjacencyOptions> expected =
        Map.of(
            "off",
            TemporalAdjacencyOptions.off(),
            "auto",
            TemporalAdjacencyOptions.auto(),
            "eager:knows.ts, knows.since",
            TemporalAdjacencyOptions.eager(List.of("knows.ts", "knows.since")));
    for (Map.Entry<String, TemporalAdjacencyOptions> entry : expected.entrySet()) {
      DatabaseOptions options =
          BenchmarkWorker.databaseOptions(
              CodegenOptions.Mode.INTERPRETED,
              2,
              false,
              true,
              1L << 30,
              0,
              Map.of("adjacency.temporal", entry.getKey()));
      assertEquals(entry.getValue(), options.temporalAdjacency(), entry.getKey());
    }
    DatabaseOptions defaults =
        BenchmarkWorker.databaseOptions(
            CodegenOptions.Mode.INTERPRETED, 2, false, true, 1L << 30, 0, Map.of());
    assertEquals(TemporalAdjacencyOptions.auto(), defaults.temporalAdjacency());
  }

  private static WorkerSpec withEngineOptions(WorkerSpec spec, Map<String, String> options) {
    return new WorkerSpec(
        spec.queryIndex(),
        spec.name(),
        spec.cypher(),
        spec.parameters(),
        spec.mode(),
        spec.fork(),
        spec.database(),
        spec.threads(),
        spec.memoryBudgetBytes(),
        spec.queryMemoryLimitBytes(),
        spec.oneWorkerPerPipeline(),
        spec.executionRegion(),
        spec.warmupMin(),
        spec.warmupMax(),
        spec.window(),
        spec.spread(),
        spec.runs(),
        spec.measureMin(),
        spec.measureMax(),
        spec.recording(),
        options,
        false,
        0);
  }

  @Test
  void theMeasuredRunsHaveAscendingPhaseSplits() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(quick(FILTER, CodegenOptions.Mode.INTERPRETED), null);
    List<?> measured = (List<?>) outcome.get("measuredNanos");
    Map<String, Object> split = map(outcome.get("phaseSplit"));
    List<?> started = (List<?>) split.get("startedNanos");
    List<?> firstBatch = (List<?>) split.get("firstBatchNanos");
    List<?> drained = (List<?>) split.get("drainedNanos");
    List<?> produced = (List<?>) split.get("producedNanos");
    assertEquals(measured.size(), started.size());
    assertEquals(measured.size(), produced.size());
    for (int i = 0; i < measured.size(); i++) {
      long start = number(started.get(i));
      long first = number(firstBatch.get(i));
      long end = number(drained.get(i));
      long engine = number(produced.get(i));
      assertTrue(0 <= start && start <= first && first <= end, split.toString());
      assertTrue(0 < engine && engine <= end, "production ends inside the window: " + split);
      assertEquals(number(measured.get(i)), end, "the last equals the execution's time");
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
            quick.measureMin(),
            quick.measureMax(),
            file,
            Map.of(),
            false,
            0);
    Map<String, Object> outcome = BenchmarkWorker.run(recorded, null);
    assertEquals("ok", outcome.get("status"), String.valueOf(outcome.get("message")));
    boolean queryEvent = false;
    for (RecordedEvent event : RecordingFile.readAllEvents(file)) {
      queryEvent |= event.getEventType().getName().equals("ladybug4j.Query");
    }
    assertTrue(queryEvent, "the recording holds the project's query events");
  }

  /** A JIT compilation clock that never advances. */
  private static final LongSupplier NO_COMPILATION = () -> 0;

  /** A JIT compilation clock that advances 20 ms with every reading. */
  private static LongSupplier compilingClock() {
    AtomicLong millis = new AtomicLong();
    return () -> millis.addAndGet(20);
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
            null,
            (execution, rows) -> rows,
            NO_COMPILATION);
    Map<String, Object> warmup = map(outcome.get("warmup"));
    assertEquals(Boolean.TRUE, warmup.get("stable"));
    assertNull(warmup.get("unstableBecause"));
    assertEquals(0L, number(warmup.get("compilationMillis")));
    assertTrue(number(warmup.get("runs")) >= 3, warmup.toString());
    // A quiet compilation span takes at least a second.
    assertTrue(number(warmup.get("nanos")) >= BenchmarkWorker.QUIET_SPAN_NANOS, warmup.toString());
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
  void warmupContinuesWhileCodeIsCompiled() {
    Duration max = Duration.ofMillis(1500);
    Map<String, Object> outcome =
        BenchmarkWorker.run(
            spec(
                FILTER,
                CodegenOptions.Mode.INTERPRETED,
                Duration.ZERO,
                max,
                1000,
                2,
                Duration.ofSeconds(10)),
            null,
            (execution, rows) -> rows,
            compilingClock());
    Map<String, Object> warmup = map(outcome.get("warmup"));
    assertEquals(Boolean.FALSE, warmup.get("stable"));
    assertEquals("compilation", warmup.get("unstableBecause"));
    assertTrue(number(warmup.get("nanos")) >= max.toNanos(), warmup.toString());
    assertTrue(number(warmup.get("compilationMillis")) > 0, warmup.toString());
    Map<String, Object> compilation = map(outcome.get("compilation"));
    assertTrue(number(compilation.get("measuredMillis")) > 0, compilation.toString());
  }

  @Test
  void warmupNamesBothFailedConditions() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(
            spec(
                FILTER,
                CodegenOptions.Mode.INTERPRETED,
                Duration.ZERO,
                Duration.ofMillis(300),
                0,
                2,
                Duration.ofSeconds(10)),
            null,
            (execution, rows) -> rows,
            compilingClock());
    assertEquals("both", map(outcome.get("warmup")).get("unstableBecause"));
  }

  @Test
  void aSpreadFailureIsNamedWhenNothingCompiles() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(
            spec(
                FILTER,
                CodegenOptions.Mode.INTERPRETED,
                Duration.ZERO,
                Duration.ofMillis(3500),
                0,
                2,
                Duration.ofSeconds(10)),
            null,
            (execution, rows) -> rows,
            NO_COMPILATION);
    Map<String, Object> warmup = map(outcome.get("warmup"));
    assertEquals("spread", warmup.get("unstableBecause"));
    Map<String, Object> compilation = map(outcome.get("compilation"));
    assertEquals(0L, number(compilation.get("measuredMillis")));
    assertNotNull(compilation.get("measuredC2Compilations"));
  }

  @Test
  void aJvmWithoutACompilationClockWarmsUpOnTheSpreadAlone() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(
            spec(
                FILTER,
                CodegenOptions.Mode.INTERPRETED,
                Duration.ZERO,
                Duration.ofSeconds(30),
                1000,
                2,
                Duration.ofSeconds(10)),
            null,
            (execution, rows) -> rows,
            () -> -1);
    Map<String, Object> warmup = map(outcome.get("warmup"));
    assertEquals(Boolean.TRUE, warmup.get("stable"));
    assertTrue(number(warmup.get("nanos")) < BenchmarkWorker.QUIET_SPAN_NANOS, warmup.toString());
    assertNull(warmup.get("compilationMillis"), "absent, never zero");
    assertNull(map(outcome.get("compilation")).get("measuredMillis"), "absent, never zero");
  }

  @Test
  void theMeasuredWindowRecordsTheJvmCompilationClock() {
    Map<String, Object> outcome =
        BenchmarkWorker.run(
            spec(
                FILTER,
                CodegenOptions.Mode.INTERPRETED,
                Duration.ZERO,
                Duration.ZERO,
                1000,
                200,
                Duration.ofSeconds(20)),
            null);
    assertEquals("ok", outcome.get("status"), String.valueOf(outcome.get("message")));
    // The test JVM is shared and already warm, so the amounts may be zero; they are present
    // because this JVM exposes its compilation time.
    Map<String, Object> compilation = map(outcome.get("compilation"));
    assertTrue(number(compilation.get("measuredMillis")) >= 0, compilation.toString());
    assertTrue(number(compilation.get("measuredC2Compilations")) >= 0, compilation.toString());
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
  void measuringContinuesUntilTheMinimumTimeAfterTheRuns() {
    WorkerSpec quick =
        spec(
            FILTER,
            CodegenOptions.Mode.INTERPRETED,
            Duration.ZERO,
            Duration.ofMillis(100),
            1000,
            2,
            Duration.ofSeconds(30));
    Duration minimum = Duration.ofMillis(500);
    WorkerSpec timed =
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
            minimum,
            quick.measureMax(),
            null,
            Map.of(),
            false,
            0);
    Map<String, Object> outcome = BenchmarkWorker.run(timed, null);
    assertEquals("ok", outcome.get("status"), String.valueOf(outcome.get("message")));
    List<?> times = (List<?>) outcome.get("measuredNanos");
    long total = 0;
    for (Object time : times) {
      total += ((Number) time).longValue();
    }
    assertTrue(times.size() > 2, "more than the runs: " + times.size());
    assertTrue(total >= minimum.toNanos() * 9 / 10, "measured nanos " + total);
    Map<String, Object> window = map(outcome.get("measuredWindow"));
    assertNotNull(window.get("slowShare"));
    assertNotNull(window.get("longestSlowStreak"));
  }

  @Test
  void generatedStageClassesAreRecognizedAsHiddenClasses() {
    for (String name :
        List.of(
            "io.github.semyonsinchenko.ladybug4j.codegen.generated.Stage_aaa79de1a9aae111",
            "io.github.semyonsinchenko.ladybug4j.codegen.generated.Stage_aaa79de1a9aae111"
                + "/0x00000000913a4000",
            "io/github/semyonsinchenko/ladybug4j/codegen/generated/Stage_aaa79de1a9aae111"
                + "/0x00000000913a4000",
            // The JDK 25 JFR form of a hidden class name.
            "io.github.semyonsinchenko.ladybug4j.codegen.generated.Stage_aaa79de1a9aae111"
                + ".0x0000000060264400")) {
      assertTrue(BenchmarkWorker.STAGE_CLASS.matcher(name).find(), name);
    }
    assertFalse(
        BenchmarkWorker.STAGE_CLASS
            .matcher("io.github.semyonsinchenko.ladybug4j.StageFrame")
            .find());
    assertFalse(
        BenchmarkWorker.STAGE_CLASS
            .matcher(
                "io.github.semyonsinchenko.ladybug4j.codegen.generated.Stage_aaa79de1a9aae111x")
            .find());
  }

  @Test
  void slowStreaksCountRunsAboveOneAndAHalfMedians() {
    List<Object> times = List.of(10L, 10L, 31L, 32L, 33L, 10L, 10L, 40L, 10L, 10L);
    long[] slow = BenchmarkWorker.slowStreaks(times);
    assertEquals(4, slow[0], "slow runs");
    assertEquals(3, slow[1], "longest streak");
    assertEquals(0, BenchmarkWorker.slowStreaks(List.of())[1]);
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
    // The scan reads only the three predicate columns, so it owns the conjuncts: one kernel per
    // predicate stage.
    assertEquals(3L, number(cold.get("cacheMisses")), cold.toString());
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
