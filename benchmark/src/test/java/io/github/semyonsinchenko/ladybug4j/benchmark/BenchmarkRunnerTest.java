package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The controller of change 102 (tasks 6.1, 6.2, and 6.4). Workers run in this JVM through a
 * recording launcher, or as stand-in outcomes, so no runner worker JVM is forked; the fork timeout
 * is exercised on a sleeping test-class JVM.
 */
@Timeout(180)
class BenchmarkRunnerTest {

  private static final List<String> QUICK =
      List.of("--warmup-min", "0ms", "--warmup-max", "100ms", "--runs", "2", "--threads", "2");

  @TempDir Path directory;

  /**
   * Runs workers in this JVM, one at a time as the controller calls it, and records the order and
   * the most workers alive at once. {@code outcomes} may replace a worker by a stand-in outcome.
   */
  static final class RecordingLauncher implements WorkerLauncher {

    final List<String> order = new ArrayList<>();
    final AtomicInteger live = new AtomicInteger();
    int mostLive;
    private final Function<WorkerSpec, Map<String, Object>> outcomes;

    RecordingLauncher(Function<WorkerSpec, Map<String, Object>> outcomes) {
      this.outcomes = outcomes;
    }

    @Override
    public Ended launch(Path specFile, Path outcomeFile, Path logFile, Duration timeout)
        throws IOException {
      mostLive = Math.max(mostLive, live.incrementAndGet());
      long spawnedEpoch = Ended.epochNanos();
      long spawned = System.nanoTime();
      try {
        Map<?, ?> json = (Map<?, ?>) MiniJson.parse(Files.readString(specFile));
        if (LoadSpec.isLoad(json)) {
          LoadSpec load = LoadSpec.fromJson(json);
          assertEquals(load, LoadSpec.fromJson(load.toJson()), "the load spec round-trips");
          order.add("load/" + WorkerSpec.modeName(load.mode()));
          JsonWriter.writeAtomically(outcomeFile, LoadWorker.run(load));
          return new Ended(false, 0, spawnedEpoch, System.nanoTime() - spawned);
        }
        WorkerSpec spec = WorkerSpec.fromJson(json);
        assertEquals(spec, WorkerSpec.fromJson(spec.toJson()), "the spec file round-trips");
        order.add(spec.name() + "/" + WorkerSpec.modeName(spec.mode()));
        Map<String, Object> outcome = outcomes.apply(spec);
        if (outcome == null) {
          outcome = BenchmarkWorker.run(spec, outcomeFile);
        }
        JsonWriter.writeAtomically(outcomeFile, outcome);
        return new Ended(false, 0, spawnedEpoch, System.nanoTime() - spawned);
      } finally {
        live.decrementAndGet();
      }
    }
  }

  /** A stand-in worker outcome with {@code rows} rows, a checksum, and measured times. */
  static Map<String, Object> outcome(long rows, String unordered, List<Long> measured) {
    Map<String, Object> cold = new LinkedHashMap<>();
    cold.put("openNanos", 1L);
    cold.put("prepareNanos", 2L);
    cold.put("firstExecutionNanos", 3L);
    cold.put("totalNanos", 6L);
    Map<String, Object> warmup = new LinkedHashMap<>();
    warmup.put("runs", 5L);
    warmup.put("nanos", 100L);
    warmup.put("stable", true);
    Map<String, Object> outcome = new LinkedHashMap<>();
    outcome.put("status", "ok");
    outcome.put("diagnosticId", null);
    outcome.put("message", null);
    outcome.put("availableProcessors", 2L);
    outcome.put("rows", rows);
    outcome.put("columnTypes", List.of("INT64"));
    outcome.put("checksum", "00000000000000aa");
    outcome.put("unorderedChecksum", unordered);
    outcome.put("orderStable", true);
    outcome.put("cold", cold);
    outcome.put("warmup", warmup);
    outcome.put("measuredNanos", new ArrayList<Object>(measured));
    outcome.put("codegen", null);
    outcome.put("c2", null);
    return outcome;
  }

  private Path queries(String... entries) throws IOException {
    Path file = directory.resolve("queries.json");
    Files.writeString(
        file,
        "{\"schema\": \"ladybug4j.benchmark-queries/1\", \"queries\": ["
            + String.join(",", entries)
            + "]}");
    return file;
  }

  private static String entry(String name, String cypher) {
    return "{\"name\": \"" + name + "\", \"cypher\": \"" + cypher.replace("\"", "\\\"") + "\"}";
  }

  /** The exit code and the result document of one run. */
  record Result(int exitCode, Map<String, Object> document, String out, String err) {}

  private Result run(WorkerLauncher launcher, Path queries, String... extra) throws IOException {
    List<String> args = new ArrayList<>(QUICK);
    args.addAll(Arrays.asList(extra));
    return runWith(launcher, PageCacheDrop.SYSTEM, queries, args.toArray(String[]::new));
  }

  /** A run with {@code pageCache} as the page-cache drop and without the quick warm-up options. */
  @SuppressWarnings("unchecked")
  private Result runWith(
      WorkerLauncher launcher, PageCacheDrop pageCache, Path queries, String... extra)
      throws IOException {
    Path out = directory.resolve("out/result.json");
    List<String> args =
        new ArrayList<>(
            List.of(
                "--db",
                BenchmarkWorkerTest.database().toString(),
                "--queries",
                queries.toString(),
                "--out",
                out.toString()));
    args.addAll(Arrays.asList(extra));
    ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    int code =
        BenchmarkRunner.run(
            args.toArray(String[]::new),
            directory,
            new PrintStream(stdout, true, StandardCharsets.UTF_8),
            new PrintStream(stderr, true, StandardCharsets.UTF_8),
            options -> launcher,
            pageCache);
    Map<String, Object> document =
        Files.isRegularFile(out)
            ? (Map<String, Object>) MiniJson.parse(Files.readString(out))
            : null;
    return new Result(
        code,
        document,
        stdout.toString(StandardCharsets.UTF_8),
        stderr.toString(StandardCharsets.UTF_8));
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> entries(Map<String, Object> document) {
    return (List<Map<String, Object>>) document.get("queries");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    return (Map<String, Object>) value;
  }

  // Forks (task 6.1)

  @Test
  void modesRotatePerQueryAndWorkersNeverOverlap() throws IOException {
    RecordingLauncher launcher = new RecordingLauncher(spec -> null);
    Result result =
        run(
            launcher,
            queries(
                entry("a", BenchmarkWorkerTest.FILTER), entry("b", "MATCH (t:Tag) RETURN t.name")),
            "--modes",
            "interpreted,eager,tiered");
    assertEquals(0, result.exitCode(), result.out() + result.err());
    assertEquals(
        List.of("a/interpreted", "a/eager", "a/tiered", "b/eager", "b/tiered", "b/interpreted"),
        launcher.order);
    assertEquals(1, launcher.mostLive);
    List<String> listed = new ArrayList<>();
    for (Map<String, Object> entry : entries(result.document())) {
      listed.add(entry.get("name") + "/" + entry.get("mode"));
      assertEquals("ok", entry.get("status"));
      assertEquals(Boolean.TRUE, entry.get("consistentAcrossModes"));
    }
    assertEquals(
        List.of("a/interpreted", "a/eager", "a/tiered", "b/interpreted", "b/eager", "b/tiered"),
        listed);
  }

  @Test
  void aWorkerPastItsTimeoutIsStoppedAndLaterForksStillRun() throws IOException {
    ProcessWorkerLauncher sleeper =
        new ProcessWorkerLauncher(
            List.of(
                ProcessWorkerLauncher.runningJava(),
                "-Xmx64m",
                "-cp",
                System.getProperty("java.class.path"),
                Sleeper.class.getName()));
    RecordingLauncher inProcess = new RecordingLauncher(spec -> null);
    WorkerLauncher mixed =
        (specFile, outcomeFile, logFile, timeout) ->
            WorkerSpec.fromJson((Map<?, ?>) MiniJson.parse(Files.readString(specFile)))
                    .name()
                    .equals("slow")
                ? sleeper.launch(specFile, outcomeFile, logFile, timeout)
                : inProcess.launch(specFile, outcomeFile, logFile, timeout);
    long start = System.nanoTime();
    Result result =
        run(
            mixed,
            queries(
                entry("slow", BenchmarkWorkerTest.FILTER),
                entry("fast", BenchmarkWorkerTest.FILTER)),
            "--fork-timeout",
            "1s");
    assertTrue(
        System.nanoTime() - start < Duration.ofSeconds(50).toNanos(), "the sleeper was stopped");
    assertEquals(1, result.exitCode());
    List<Map<String, Object>> entries = entries(result.document());
    assertEquals("timeout", entries.get(0).get("status"));
    assertNull(entries.get(0).get("warm"));
    assertEquals("ok", entries.get(1).get("status"));
    assertEquals(List.of("fast/interpreted"), inProcess.order);
    assertTrue(
        Files.isRegularFile(directory.resolve("out/workers/result/q1-interpreted-fork1.log")));
  }

  /** A worker stand-in that never ends on its own. */
  public static final class Sleeper {
    public static void main(String[] args) throws InterruptedException {
      Thread.sleep(Duration.ofSeconds(60));
    }
  }

  // Parameters, statistics, consistency, exit codes (task 6.2)

  @Test
  void parameterizedQueryIsMeasuredWithItsValues() throws IOException {
    RecordingLauncher launcher = new RecordingLauncher(spec -> null);
    Result result =
        run(
            launcher,
            queries(
                "{\"name\": \"p\", \"cypher\": \"MATCH (p:Person) WHERE p.ID = $id AND p.firstName"
                    + " = $name AND $flag AND $nothing IS NULL AND p.birthday > $since RETURN"
                    + " p.ID\", \"parameters\": {\"id\": 1000042, \"name\": \"First001\", \"flag\":"
                    + " true, \"nothing\": null, \"since\": {\"date\": \"1900-01-01\"}}}"));
    assertEquals(0, result.exitCode(), String.valueOf(result.document()));
    assertEquals(List.of("p/interpreted"), launcher.order);
    Map<String, Object> entry = entries(result.document()).getFirst();
    assertEquals("ok", entry.get("status"), String.valueOf(entry));
    assertEquals(1L, ((Number) entry.get("rows")).longValue());
  }

  @Test
  void unmappableParameterValuesAreUnsupportedWithoutAFork() throws IOException {
    RecordingLauncher launcher = new RecordingLauncher(spec -> null);
    Result result =
        run(
            launcher,
            queries(
                "{\"name\": \"fraction\", \"cypher\": \"RETURN $x\","
                    + " \"parameters\": {\"x\": 1.5}},"
                    + "{\"name\": \"array\", \"cypher\": \"RETURN $x\","
                    + " \"parameters\": {\"x\": [1]}},"
                    + "{\"name\": \"object\", \"cypher\": \"RETURN $x\","
                    + " \"parameters\": {\"x\": {\"a\": 1}}}"));
    assertEquals(0, result.exitCode());
    assertEquals(List.of(), launcher.order);
    for (Map<String, Object> entry : entries(result.document())) {
      assertEquals("unsupported", entry.get("status"));
      assertEquals("LBJ-main-client-parameter-types", entry.get("diagnosticId"));
      assertTrue(((String) entry.get("message")).contains("parameter x"), entry.toString());
      assertNull(entry.get("warm"));
      assertNull(entry.get("cold"));
    }
  }

  @Test
  void statisticsPoolTheMeasuredRunsOfAllForks() throws IOException {
    RecordingLauncher launcher =
        new RecordingLauncher(
            spec -> {
              List<Long> times = new ArrayList<>();
              for (long i = 1; i <= 10; i++) {
                times.add(spec.fork() * 10 + i);
              }
              return outcome(7, "00000000000000bb", times);
            });
    Result result = run(launcher, queries(entry("q", "RETURN 1")), "--forks", "2", "--runs", "10");
    assertEquals(0, result.exitCode());
    Map<String, Object> entry = entries(result.document()).getFirst();
    Map<String, Object> warm = map(entry.get("warm"));
    assertEquals(20L, warm.get("runs"));
    assertEquals(10.5, ((Number) warm.get("medianNanos")).doubleValue());
    assertEquals(19L, warm.get("p95Nanos"));
    assertEquals(10.5, ((Number) warm.get("meanNanos")).doubleValue());
    assertEquals(1L, warm.get("minNanos"));
    assertEquals(2, ((List<?>) entry.get("cold")).size());
    assertEquals(2, ((List<?>) entry.get("warmup")).size());
    assertNull(entry.get("consistentAcrossModes"), "one mode has nothing to compare");
  }

  @Test
  void eachForksWarmMedianIsListedBesideThePooledStatistics() throws IOException {
    // Two forks that settle into different steady states: 1..10 ns and 101..110 ns.
    RecordingLauncher launcher =
        new RecordingLauncher(
            spec -> {
              List<Long> times = new ArrayList<>();
              for (long i = 1; i <= 10; i++) {
                times.add(spec.fork() * 100 + i);
              }
              return outcome(7, "00000000000000bb", times);
            });
    Result result = run(launcher, queries(entry("q", "RETURN 1")), "--forks", "2", "--runs", "10");
    assertEquals(0, result.exitCode());
    Map<String, Object> warm = map(entries(result.document()).getFirst().get("warm"));
    List<?> forkMedians = (List<?>) warm.get("forkMedianNanos");
    assertEquals(2, forkMedians.size(), warm.toString());
    assertEquals(5.5, ((Number) forkMedians.get(0)).doubleValue());
    assertEquals(105.5, ((Number) forkMedians.get(1)).doubleValue());
    assertEquals(20L, warm.get("runs"));
    assertEquals(55.5, ((Number) warm.get("medianNanos")).doubleValue());
    assertEquals(55.5, ((Number) warm.get("meanNanos")).doubleValue());
    assertEquals(1L, warm.get("minNanos"));
  }

  @Test
  void modesThatDisagreeExitOne() throws IOException {
    RecordingLauncher launcher =
        new RecordingLauncher(
            spec ->
                outcome(
                    7,
                    spec.mode().name().equals("EAGER") ? "00000000000000cc" : "00000000000000bb",
                    List.of(5L)));
    Result result = run(launcher, queries(entry("q", "RETURN 1")), "--modes", "interpreted,eager");
    assertEquals(1, result.exitCode());
    for (Map<String, Object> entry : entries(result.document())) {
      assertEquals(Boolean.FALSE, entry.get("consistentAcrossModes"));
      assertEquals("ok", entry.get("status"));
    }
    assertTrue(result.out().contains("results differ between modes"), result.out());
  }

  @Test
  void anUnsupportedQueryThenASupportedOneExitsZero() throws IOException {
    RecordingLauncher launcher = new RecordingLauncher(spec -> null);
    Result result =
        run(
            launcher,
            queries(
                entry("unwind", BenchmarkWorkerTest.UNSUPPORTED),
                entry("filter", BenchmarkWorkerTest.FILTER)));
    assertEquals(0, result.exitCode(), result.out());
    List<Map<String, Object>> entries = entries(result.document());
    assertEquals("unsupported", entries.get(0).get("status"));
    assertEquals("LBJ-parser-unsupported-clauses", entries.get(0).get("diagnosticId"));
    assertNull(entries.get(0).get("warm"));
    assertNull(entries.get(0).get("cold"));
    assertEquals("ok", entries.get(1).get("status"));
    assertEquals(2L, map(entries.get(1).get("warm")).get("runs"));
  }

  @Test
  void aFailingQueryExitsOneAndTheRestStillRuns() throws IOException {
    RecordingLauncher launcher = new RecordingLauncher(spec -> null);
    Result result =
        run(
            launcher,
            queries(
                entry("broken", "MATCH (p:Person RETURN p"),
                entry("filter", BenchmarkWorkerTest.FILTER)));
    assertEquals(1, result.exitCode());
    List<Map<String, Object>> entries = entries(result.document());
    assertEquals("failed", entries.get(0).get("status"));
    assertTrue(entries.get(0).get("message") instanceof String);
    assertEquals("ok", entries.get(1).get("status"));
  }

  // The result document (task 6.4)

  private static Set<String> helpFields(String heading) {
    String help = RunnerOptions.HELP;
    int start = help.indexOf(heading);
    String block = help.substring(start + heading.length(), help.indexOf("\n\n", start));
    Set<String> fields = new LinkedHashSet<>();
    for (String field : block.split("[,\\s]+")) {
      if (!field.isBlank()) {
        fields.add(field);
      }
    }
    return fields;
  }

  @Test
  void aRunWritesTheCompleteDocumentAndLeavesTheDatabaseUnchanged() throws IOException {
    Path database = BenchmarkWorkerTest.database();
    String before = BenchmarkRunner.sha256(database);
    RecordingLauncher launcher = new RecordingLauncher(spec -> null);
    Result result = run(launcher, queries(entry("filter", BenchmarkWorkerTest.FILTER)));
    assertEquals(0, result.exitCode());
    Map<String, Object> document = result.document();
    assertEquals(helpFields("Result file fields:"), document.keySet());
    for (Map<String, Object> entry : entries(document)) {
      assertEquals(helpFields("Each entry of queries, one per query and mode:"), entry.keySet());
    }
    assertEquals("ladybug4j.benchmark-result/1", document.get("schema"));
    assertEquals("ladybug4j", document.get("engine"));
    Map<String, Object> facts = map(document.get("database"));
    assertEquals(49L, facts.get("storageVersion"));
    assertEquals(before, facts.get("sha256"));
    assertEquals(Files.size(database), facts.get("sizeBytes"));
    assertEquals(before, BenchmarkRunner.sha256(database), "the database is byte-identical");
    for (String section : List.of("settings", "engineOptions", "jvm", "os", "machine")) {
      assertTrue(document.get(section) instanceof Map<?, ?>, section);
    }
    Map<String, Object> engineOptions = map(document.get("engineOptions"));
    assertEquals(2L, engineOptions.get("threads"));
    assertEquals(
        engineOptions.get("memoryBudgetBytes"),
        engineOptions.get("queryMemoryLimitBytes"),
        "without --query-memory-limit a query may use the whole budget");
    assertTrue(map(document.get("machine")).containsKey("governors"));
    Map<String, Object> entry = entries(document).getFirst();
    assertEquals(1, ((List<?>) entry.get("cold")).size());
    assertEquals(1, ((List<?>) entry.get("codegen")).size());
    assertEquals(1, ((List<?>) entry.get("c2")).size());
    assertTrue(result.out().contains("Results written to"), result.out());
  }

  @Test
  void theDocumentRecordsTheBudgetAndTheEffectivePerQueryLimit() throws IOException {
    List<WorkerSpec> specs = new ArrayList<>();
    RecordingLauncher launcher =
        new RecordingLauncher(
            spec -> {
              specs.add(spec);
              return outcome(1, "00000000000000aa", List.of(10L, 11L));
            });
    Path queries = queries(entry("filter", BenchmarkWorkerTest.FILTER));
    Result below = run(launcher, queries, "--memory-budget", "24g", "--query-memory-limit", "20g");
    assertEquals(0, below.exitCode(), below.err());
    assertEquals(20L << 30, specs.getFirst().queryMemoryLimitBytes());
    Map<String, Object> engineOptions = map(below.document().get("engineOptions"));
    assertEquals(24L << 30, engineOptions.get("memoryBudgetBytes"));
    assertEquals(20L << 30, engineOptions.get("queryMemoryLimitBytes"));
    Result above = run(launcher, queries, "--memory-budget", "4g", "--query-memory-limit", "8g");
    assertEquals(0, above.exitCode(), above.err());
    assertEquals(4L << 30, map(above.document().get("engineOptions")).get("queryMemoryLimitBytes"));
  }

  @Test
  void theDocumentRecordsEveryEngineOptionAndEveryForkUsesIt() throws IOException {
    Map<String, String> expected =
        Map.of("region.chunkBytes", "1048576", "join.directEnabled", "false");
    AtomicInteger forks = new AtomicInteger();
    RecordingLauncher launcher =
        new RecordingLauncher(
            spec -> {
              assertEquals(expected, spec.engineOptions(), "the fork's spec");
              forks.incrementAndGet();
              return null;
            });
    Result result =
        run(
            launcher,
            queries(entry("filter", BenchmarkWorkerTest.FILTER)),
            "--engine-option",
            "region.chunkBytes=1048576",
            "--engine-option",
            "join.directEnabled=false");
    assertEquals(0, result.exitCode(), result.err());
    assertEquals(1, forks.get());
    Map<String, Object> recorded =
        map(map(result.document().get("engineOptions")).get("measurementOptions"));
    assertEquals(expected, recorded);
    assertEquals(
        List.of("region.chunkBytes", "join.directEnabled"), List.copyOf(recorded.keySet()));
    Map<String, Object> none =
        map(
            run(
                    new RecordingLauncher(spec -> null),
                    queries(entry("filter", BenchmarkWorkerTest.FILTER)))
                .document()
                .get("engineOptions"));
    assertEquals(Map.of(), none.get("measurementOptions"));
  }

  @Test
  void aLoadRunWritesTheLoadDocumentWithOneWorkerPerMode() throws IOException {
    RecordingLauncher launcher = new RecordingLauncher(spec -> null);
    Result result =
        run(
            launcher,
            queries(
                entry("filter", BenchmarkWorkerTest.FILTER),
                entry("eligible", BenchmarkWorkerTest.ELIGIBLE),
                entry("unwind", BenchmarkWorkerTest.UNSUPPORTED)),
            "--clients",
            "2",
            "--load-warmup",
            "200ms",
            "--load-measure",
            "1s",
            "--modes",
            "interpreted,eager");
    assertEquals(0, result.exitCode(), result.out());
    assertEquals(List.of("load/interpreted", "load/eager"), launcher.order);
    assertEquals(1, launcher.mostLive);
    Map<String, Object> document = result.document();
    assertEquals(helpFields("Load result file fields:"), document.keySet());
    assertEquals("ladybug4j.load-result/1", document.get("schema"));
    assertEquals(2L, map(document.get("settings")).get("clients"));
    List<?> runs = (List<?>) document.get("runs");
    assertEquals(2, runs.size());
    for (Object item : runs) {
      Map<String, Object> run = map(item);
      assertEquals(helpFields("Each entry of runs, one per mode:"), run.keySet());
      assertEquals("ok", run.get("status"), String.valueOf(run.get("message")));
      long sum = 0;
      for (Object query : (List<?>) run.get("queries")) {
        Map<String, Object> entry = map(query);
        assertEquals(helpFields("Each entry of a run's queries:"), entry.keySet());
        if (entry.get("name").equals("unwind")) {
          assertEquals("unsupported", entry.get("status"));
          assertEquals("LBJ-parser-unsupported-clauses", entry.get("diagnosticId"));
          assertNull(entry.get("latency"));
          continue;
        }
        assertEquals("ok", entry.get("status"));
        long measured = ((Number) entry.get("measuredExecutions")).longValue();
        assertTrue(measured > 0, entry.get("name") + " was measured");
        Map<String, Object> latency = map(entry.get("latency"));
        assertTrue(
            ((Number) latency.get("medianNanos")).doubleValue()
                <= ((Number) latency.get("p99Nanos")).doubleValue());
        assertTrue(
            ((Number) latency.get("p99Nanos")).longValue()
                <= ((Number) latency.get("maxNanos")).longValue());
        sum += measured;
      }
      assertEquals(((Number) run.get("measuredExecutions")).longValue(), sum);
      List<?> windows = (List<?>) run.get("windows");
      assertEquals(1, windows.size(), "a 1 s measurement is one window");
      assertEquals(sum, ((Number) map(windows.getFirst()).get("executions")).longValue());
      assertNull(run.get("verificationNanos"));
      assertTrue(((Number) run.get("processCpuNanos")).longValue() > 0);
    }
  }

  /**
   * The native runner's committed load sample (change 104.7): generated by {@code
   * benchmark/harness/datasets/native_runner.py --clients 2} over the benchmark-small fixture and
   * {@code native-sample.queries.json}, never edited.
   */
  @Test
  void theNativeLoadDocumentHasTheJavaLoadFields() throws IOException {
    Map<String, Object> sample;
    try (var in = BenchmarkRunnerTest.class.getResourceAsStream("native-load-sample.json")) {
      sample = map(MiniJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
    }
    Map<String, Object> java =
        run(
                new RecordingLauncher(spec -> null),
                queries(entry("filter", BenchmarkWorkerTest.FILTER)),
                "--clients",
                "1",
                "--load-warmup",
                "0ms",
                "--load-measure",
                "200ms")
            .document();
    assertEquals(helpFields("Load result file fields:"), sample.keySet());
    assertEquals(java.get("schema"), sample.get("schema"));
    assertEquals("native", sample.get("engine"));
    assertNull(sample.get("jvm"));
    for (String section : List.of("settings", "os", "machine", "database")) {
      assertEquals(map(java.get(section)).keySet(), map(sample.get(section)).keySet(), section);
    }
    List<?> runs = (List<?>) sample.get("runs");
    assertEquals(1, runs.size());
    Map<String, Object> run = map(runs.getFirst());
    assertEquals(helpFields("Each entry of runs, one per mode:"), run.keySet());
    assertEquals("native", run.get("mode"));
    assertEquals("ok", run.get("status"));
    assertEquals(2, ((List<?>) run.get("verificationNanos")).size());
    Map<String, Object> javaRun = map(((List<?>) java.get("runs")).getFirst());
    Map<String, Object> javaQuery = map(((List<?>) javaRun.get("queries")).getFirst());
    long sum = 0;
    for (Object item : (List<?>) run.get("queries")) {
      Map<String, Object> query = map(item);
      assertEquals(helpFields("Each entry of a run's queries:"), query.keySet());
      assertEquals(map(javaQuery.get("latency")).keySet(), map(query.get("latency")).keySet());
      assertEquals(javaQuery.get("latency") == null, query.get("latency") == null);
      sum += ((Number) query.get("measuredExecutions")).longValue();
    }
    assertEquals(((Number) run.get("measuredExecutions")).longValue(), sum);
  }

  @Test
  void loadLatenciesHaveFourPercentilesAndWindowsCoverTheMeasurement() {
    long[] sorted = new long[2_000];
    for (int i = 0; i < sorted.length; i++) {
      sorted[i] = i + 1;
    }
    Map<String, Object> latency = LoadWorker.latency(sorted);
    assertEquals(1_000.5, latency.get("medianNanos"));
    assertEquals(1_900L, latency.get("p95Nanos"));
    assertEquals(1_980L, latency.get("p99Nanos"));
    assertEquals(1_998L, latency.get("p999Nanos"));
    assertEquals(2_000L, latency.get("maxNanos"));
    long minute = Duration.ofSeconds(60).toNanos();
    assertEquals(6, LoadWorker.windowCount(minute));
    List<Object> windows = LoadWorker.windows(new long[] {10, 20, 30, 40, 50, 60}, minute);
    assertEquals(6, windows.size());
    Map<String, Object> last = map(windows.getLast());
    assertEquals(Duration.ofSeconds(50).toNanos(), last.get("startNanos"));
    assertEquals(6.0, last.get("executionsPerSecond"));
    Map<String, Object> shortLast =
        map(LoadWorker.windows(new long[] {10, 5}, Duration.ofSeconds(15).toNanos()).getLast());
    assertEquals(Duration.ofSeconds(5).toNanos(), shortLast.get("nanos"));
    assertEquals(1.0, shortLast.get("executionsPerSecond"));
  }

  @Test
  void loadModeRejectsUnmappableParameterValuesBeforeAnyWorker() throws IOException {
    RecordingLauncher launcher = new RecordingLauncher(spec -> null);
    Result result =
        run(
            launcher,
            queries(
                "{\"name\": \"p\", \"cypher\": \"MATCH (p:Person) WHERE p.ID = $id RETURN p.ID\","
                    + " \"parameters\": {\"id\": 1.5}}"),
            "--clients",
            "2");
    assertEquals(2, result.exitCode());
    assertTrue(result.err().contains("load mode cannot run query p"), result.err());
    assertEquals(List.of(), launcher.order);
  }

  @Test
  void loadModeRunsParameterizedQueriesWithTheirValues() {
    LoadSpec spec =
        new LoadSpec(
            List.of("by-id"),
            List.of("MATCH (p:Person) WHERE p.ID = $id RETURN p.ID"),
            List.of(Map.of("id", 1000042L)),
            CodegenOptions.Mode.INTERPRETED,
            BenchmarkWorkerTest.database(),
            2,
            0,
            0,
            false,
            false,
            2,
            1,
            Duration.ofMillis(100),
            Duration.ofMillis(300),
            Map.of());
    Map<String, Object> run = LoadWorker.run(spec);
    Map<String, Object> query = map(((List<?>) run.get("queries")).getFirst());
    assertEquals("ok", query.get("status"), query.toString());
    assertEquals(1L, ((Number) query.get("rows")).longValue());
  }

  @Test
  void aMismatchUnderLoadReportsNoStatistics() {
    LoadSpec spec =
        new LoadSpec(
            List.of("filter"),
            List.of(BenchmarkWorkerTest.FILTER),
            List.of(Map.of()),
            CodegenOptions.Mode.INTERPRETED,
            BenchmarkWorkerTest.database(),
            2,
            0,
            0,
            false,
            false,
            2,
            1,
            Duration.ofMillis(100),
            Duration.ofMillis(500),
            Map.of());
    Map<String, Object> run = LoadWorker.run(spec, (execution, rows) -> execution == 3 ? -1 : rows);
    assertEquals("mismatch", run.get("status"));
    assertTrue(
        ((String) run.get("message")).contains("its reference has"), (String) run.get("message"));
    assertNull(run.get("measuredExecutions"));
    assertNull(map(((List<?>) run.get("queries")).getFirst()).get("latency"));
  }

  /**
   * The native runner's committed sample document (change 103): generated by {@code
   * benchmark/harness/datasets/native_runner.py} over the benchmark-small fixture, never edited.
   */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> nativeSample() throws IOException {
    try (var in = BenchmarkRunnerTest.class.getResourceAsStream("native-result-sample.json")) {
      return (Map<String, Object>)
          MiniJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  void theNativeDocumentHasTheJavaRunnersFieldsWithNullJvmAndCodegenFacts() throws IOException {
    Map<String, Object> sample = nativeSample();
    Map<String, Object> java =
        run(
                new RecordingLauncher(spec -> null),
                queries(entry("filter", BenchmarkWorkerTest.FILTER)))
            .document();
    assertEquals(helpFields("Result file fields:"), sample.keySet());
    assertEquals(java.get("schema"), sample.get("schema"));
    assertEquals("native", sample.get("engine"));
    assertNull(sample.get("jvm"));
    for (String section : List.of("settings", "os", "machine", "database")) {
      assertEquals(map(java.get(section)).keySet(), map(sample.get(section)).keySet(), section);
    }
    assertEquals(List.of("native"), map(sample.get("settings")).get("modes"));
    assertEquals(49L, map(sample.get("database")).get("storageVersion"));
    Map<String, Object> javaEntry = entries(java).getFirst();
    assertFalse(entries(sample).isEmpty());
    for (Map<String, Object> entry : entries(sample)) {
      assertEquals(helpFields("Each entry of queries, one per query and mode:"), entry.keySet());
      assertEquals("native", entry.get("mode"));
      assertEquals("ok", entry.get("status"));
      assertNull(entry.get("codegen"));
      assertNull(entry.get("c2"));
      assertNull(entry.get("jit"), "no JIT in a native fork");
      assertEquals(2, ((List<?>) entry.get("cold")).size());
      assertEquals(
          map(((List<?>) javaEntry.get("cold")).getFirst()).keySet(),
          map(((List<?>) entry.get("cold")).getFirst()).keySet());
      assertEquals(map(javaEntry.get("warm")).keySet(), map(entry.get("warm")).keySet());
      for (String perFork : List.of("series", "process")) {
        Map<String, Object> javaFork = map(((List<?>) javaEntry.get(perFork)).getFirst());
        Map<String, Object> nativeFork = map(((List<?>) entry.get(perFork)).getFirst());
        assertEquals(javaFork.keySet(), nativeFork.keySet(), perFork);
      }
      Map<String, Object> nativeProcess = map(((List<?>) entry.get("process")).getFirst());
      assertNull(nativeProcess.get("safepoints"), "no JVM in a native fork");
      assertEquals(
          map(map(((List<?>) javaEntry.get("process")).getFirst()).get("measured")).keySet(),
          map(nativeProcess.get("measured")).keySet());
    }
  }

  @Test
  void theNativeSampleQueryFileIsAValidQueryFile() throws IOException {
    Path copy = directory.resolve("native-sample.queries.json");
    try (var in = BenchmarkRunnerTest.class.getResourceAsStream("native-sample.queries.json")) {
      Files.write(copy, in.readAllBytes());
    }
    assertEquals(2, QueryFile.read(copy).entries().size());
  }

  @Test
  void everyCommittedWorkloadQueryFileParses() throws IOException {
    Path workload = Path.of(System.getProperty("ladybug4j.rootDir"), "benchmark/harness/workload");
    assertEquals(
        30, QueryFile.read(workload.resolve("ldbc-regression.queries.json")).entries().size());
    int all = QueryFile.read(workload.resolve("temporal/temporal.queries.json")).entries().size();
    int byClass = 0;
    for (String letter : List.of("a", "b", "c")) {
      Path file = workload.resolve("temporal/temporal-" + letter + ".queries.json");
      for (QueryFile.Entry entry : QueryFile.read(file).entries()) {
        assertTrue(entry.name().startsWith(letter), entry.name());
        assertTrue(entry.parameters().isEmpty(), entry.name());
        byClass++;
      }
    }
    assertEquals(all, byClass);
  }

  // Change 150-0: start-to-ready, cold first batch, page-cache drop, cold repeats and series

  /** 2,353 two-hop knows paths natively: more rows than one batch of 1,024 holds. */
  private static final String MANY_ROWS =
      "MATCH (a:Person)-[:knows]->(:Person)-[:knows]->(c:Person) RETURN a.ID, c.ID";

  private static long number(Object value) {
    return ((Number) value).longValue();
  }

  @Test
  void aForkRecordsItsStartToReadyAndItsColdFirstBatch() throws IOException {
    Result result =
        run(
            new RecordingLauncher(spec -> null),
            queries(entry("many", MANY_ROWS)),
            "--engine-option",
            "execution.vectorCapacity=1024");
    assertEquals(0, result.exitCode(), result.out() + result.err());
    Map<String, Object> entry = entries(result.document()).getFirst();
    assertEquals("ok", entry.get("status"), String.valueOf(entry.get("message")));
    assertTrue(number(entry.get("rows")) > 1024, "several batches: " + entry.get("rows"));
    Map<String, Object> cold = map(((List<?>) entry.get("cold")).getFirst());
    long phases =
        number(cold.get("openNanos"))
            + number(cold.get("prepareNanos"))
            + number(cold.get("firstExecutionNanos"));
    assertTrue(number(cold.get("processStartToOpenNanos")) > 0, cold.toString());
    assertTrue(number(cold.get("spawnToExitNanos")) >= phases, cold.toString());
    long firstBatch = number(cold.get("firstBatchNanos"));
    assertTrue(
        0 < firstBatch && firstBatch <= number(cold.get("firstExecutionNanos")), cold.toString());
  }

  @Test
  void aPageCacheThatCannotBeDroppedRefusesBeforeAnyFork() throws IOException {
    RecordingLauncher launcher = new RecordingLauncher(spec -> null);
    Result result =
        runWith(
            launcher,
            new PageCacheDrop(directory.resolve("missing/drop_caches"), false),
            queries(entry("filter", BenchmarkWorkerTest.FILTER)),
            "--drop-page-cache");
    assertEquals(2, result.exitCode(), result.err());
    assertTrue(result.err().contains("--drop-page-cache"), result.err());
    assertEquals(List.of(), launcher.order);
    assertNull(result.document());
  }

  @Test
  void thePageCacheIsDroppedBeforeEveryFork() throws IOException {
    Path drop = directory.resolve("drop_caches");
    List<String> seen = new ArrayList<>();
    RecordingLauncher inProcess = new RecordingLauncher(spec -> null);
    WorkerLauncher checking =
        (specFile, outcomeFile, logFile, timeout) -> {
          seen.add(Files.readString(drop));
          Files.delete(drop);
          return inProcess.launch(specFile, outcomeFile, logFile, timeout);
        };
    Result result =
        runWith(
            checking,
            new PageCacheDrop(drop, false),
            queries(entry("filter", BenchmarkWorkerTest.FILTER)),
            "--drop-page-cache",
            "--cold-repeats",
            "2");
    assertEquals(0, result.exitCode(), result.out() + result.err());
    assertEquals(List.of("3\n", "3\n"), seen);
    assertEquals(true, map(result.document().get("settings")).get("dropPageCache"));
  }

  @Test
  void coldRepeatsRecordOnlyColdRuns() throws IOException {
    RecordingLauncher launcher = new RecordingLauncher(spec -> null);
    Result result =
        runWith(
            launcher,
            PageCacheDrop.SYSTEM,
            queries(entry("filter", BenchmarkWorkerTest.FILTER)),
            "--cold-repeats",
            "3",
            "--threads",
            "2");
    assertEquals(0, result.exitCode(), result.out() + result.err());
    assertEquals(3, launcher.order.size());
    Map<String, Object> entry = entries(result.document()).getFirst();
    assertEquals("ok", entry.get("status"));
    assertEquals(3, ((List<?>) entry.get("cold")).size());
    for (String warmField : List.of("warm", "warmup", "series", "phaseSplit")) {
      assertNull(entry.get(warmField), warmField);
    }
    Map<String, Object> settings = map(result.document().get("settings"));
    assertEquals(3L, settings.get("coldRepeats"));
    assertEquals(3L, settings.get("forks"));
  }

  @Test
  void aSeriesRecordsEveryExecutionInOrder() throws IOException {
    Result result =
        runWith(
            new RecordingLauncher(spec -> null),
            PageCacheDrop.SYSTEM,
            queries(entry("filter", BenchmarkWorkerTest.FILTER)),
            "--series",
            "200",
            "--forks",
            "2",
            "--threads",
            "2");
    assertEquals(0, result.exitCode(), result.out() + result.err());
    Map<String, Object> entry = entries(result.document()).getFirst();
    assertNull(entry.get("warmup"), "no warm-up in a series");
    List<?> series = (List<?>) entry.get("series");
    List<?> splits = (List<?>) entry.get("phaseSplit");
    assertEquals(2, series.size());
    for (int fork = 0; fork < 2; fork++) {
      Map<String, Object> forkSeries = map(series.get(fork));
      assertEquals(200L, forkSeries.get("executions"));
      assertEquals(0L, forkSeries.get("warmupExecutions"));
      assertEquals(false, forkSeries.get("sampled"));
      assertEquals(
          map(splits.get(fork)).get("drainedNanos"),
          forkSeries.get("nanos"),
          "every execution time, in execution order");
    }
    assertEquals(400L, map(entry.get("warm")).get("runs"));
  }

  @Test
  void aStoppedRunLeavesTheEarlierDocumentWhole() throws IOException {
    Path out = directory.resolve("out/result.json");
    Files.createDirectories(out.getParent());
    Files.writeString(out, "{\"earlier\": true}\n");
    AtomicInteger forks = new AtomicInteger();
    RecordingLauncher inProcess = new RecordingLauncher(spec -> null);
    WorkerLauncher stopping =
        (specFile, outcomeFile, logFile, timeout) -> {
          if (forks.incrementAndGet() == 2) {
            throw new UncheckedIOException(new IOException("stopped between two forks"));
          }
          return inProcess.launch(specFile, outcomeFile, logFile, timeout);
        };
    assertThrows(
        UncheckedIOException.class,
        () ->
            run(
                stopping,
                queries(
                    entry("a", BenchmarkWorkerTest.FILTER),
                    entry("b", BenchmarkWorkerTest.FILTER))));
    assertEquals("{\"earlier\": true}\n", Files.readString(out));
    try (Stream<Path> files = Files.list(out.getParent())) {
      assertFalse(files.anyMatch(file -> file.getFileName().toString().endsWith(".tmp")));
    }
  }
}
