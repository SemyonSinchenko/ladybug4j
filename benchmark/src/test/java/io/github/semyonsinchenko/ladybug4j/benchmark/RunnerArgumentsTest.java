package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryParameters;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The runner's arguments, query file, and help: every rejected input exits with code 2 before any
 * worker starts.
 */
class RunnerArgumentsTest {

  @TempDir Path directory;

  /** The exit code, standard output, and standard error of one controller run. */
  record Run(int exitCode, String out, String err) {}

  /** Runs the controller with a launcher that fails the test if any worker would start. */
  static Run run(Path workingDirectory, String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        BenchmarkRunner.run(
            args,
            workingDirectory,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8),
            options ->
                (specFile, outcomeFile, logFile, timeout) -> {
                  throw new AssertionError("a worker started for " + specFile);
                });
    return new Run(
        code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private Path queries(String body) throws IOException {
    Path file = directory.resolve("queries.json");
    Files.writeString(
        file, "{\"schema\": \"ladybug4j.benchmark-queries/1\", \"queries\": [" + body + "]}");
    return file;
  }

  private Path validQueries() throws IOException {
    return queries("{\"name\": \"q1\", \"cypher\": \"MATCH (p:Person) RETURN p.ID\"}");
  }

  private static String db() {
    return BenchmarkWorkerTest.database().toString();
  }

  private void rejected(String expected, String... args) {
    Run run = run(directory, args);
    assertEquals(2, run.exitCode(), run.err());
    assertTrue(run.err().contains(expected), run.err());
  }

  // Arguments

  @Test
  void theDefaultsAreTheHarnessConfiguration() throws IOException {
    RunnerOptions options =
        RunnerOptions.parse(
            new String[] {"--db", db(), "--queries", validQueries().toString()},
            directory,
            "20261101-120000");
    assertEquals(List.of(CodegenOptions.Mode.INTERPRETED), options.modes());
    assertEquals(HarnessConfig.integer("runner.default.forks"), options.forks());
    assertEquals(HarnessConfig.millis("runner.default.warmupMinMillis"), options.warmupMin());
    assertEquals(HarnessConfig.millis("runner.default.warmupMaxMillis"), options.warmupMax());
    assertEquals(HarnessConfig.integer("runner.default.windowRuns"), options.window());
    assertEquals(HarnessConfig.number("runner.default.spread"), options.spread());
    assertEquals(HarnessConfig.integer("runner.default.runs"), options.runs());
    assertEquals(HarnessConfig.millis("runner.default.measureMinMillis"), options.measureMin());
    assertEquals(HarnessConfig.millis("runner.default.measureMaxMillis"), options.measureMax());
    assertEquals(HarnessConfig.millis("runner.default.forkTimeoutMillis"), options.forkTimeout());
    assertEquals(0, options.threads());
    assertEquals(0, options.memoryBudgetBytes());
    assertEquals(0, options.queryMemoryLimitBytes());
    assertFalse(options.oneWorkerPerPipeline());
    assertFalse(options.load());
    assertEquals(0, options.clients());
    assertEquals(HarnessConfig.integer("runner.default.seed"), options.seed());
    assertEquals(HarnessConfig.millis("runner.default.loadWarmupMillis"), options.loadWarmup());
    assertEquals(HarnessConfig.millis("runner.default.loadMeasureMillis"), options.loadMeasure());
    assertNull(options.cpus());
    assertEquals(directory.resolve("build/perf/20261101-120000-bench/result.json"), options.out());
    assertEquals(List.of(), options.jvmArgs());
    assertFalse(options.dropPageCache());
    assertEquals(0, options.coldRepeats());
    assertEquals(0, options.series());
    assertFalse(options.help());
  }

  @Test
  void coldRepeatsSetTheForksAndSeriesKeepThem() throws IOException {
    String queries = validQueries().toString();
    RunnerOptions cold =
        RunnerOptions.parse(
            new String[] {"--db", db(), "--queries", queries, "--cold-repeats", "3"},
            directory,
            "20261126-120000");
    assertEquals(3, cold.forks());
    assertEquals(3, cold.coldRepeats());
    RunnerOptions series =
        RunnerOptions.parse(
            new String[] {"--db", db(), "--queries", queries, "--series", "200", "--forks", "2"},
            directory,
            "20261126-120000");
    assertEquals(2, series.forks());
    assertEquals(200, series.series());
  }

  @Test
  void coldRepeatsAndSeriesRefuseWhatTheyReplace() throws IOException {
    String queries = validQueries().toString();
    rejected(
        "--cold-repeats and --series exclude each other",
        "--db",
        db(),
        "--queries",
        queries,
        "--cold-repeats",
        "2",
        "--series",
        "5");
    rejected(
        "do not also give --forks",
        "--db",
        db(),
        "--queries",
        queries,
        "--cold-repeats",
        "2",
        "--forks",
        "2");
    rejected(
        "--runs does not apply with --series",
        "--db",
        db(),
        "--queries",
        queries,
        "--series",
        "5",
        "--runs",
        "3");
    rejected(
        "--warmup-max does not apply with --cold-repeats",
        "--db",
        db(),
        "--queries",
        queries,
        "--cold-repeats",
        "2",
        "--warmup-max",
        "1s");
    rejected(
        "--series does not apply in load mode",
        "--db",
        db(),
        "--queries",
        queries,
        "--series",
        "5",
        "--clients",
        "2");
    rejected(
        "--drop-page-cache does not apply in load mode",
        "--db",
        db(),
        "--queries",
        queries,
        "--drop-page-cache",
        "--clients",
        "2");
    rejected(
        "--series must be at most " + ExecutionSeries.LIMIT,
        "--db",
        db(),
        "--queries",
        queries,
        "--series",
        Integer.toString(ExecutionSeries.LIMIT + 1));
    rejected(
        "--cold-repeats must be at least 1",
        "--db",
        db(),
        "--queries",
        queries,
        "--cold-repeats",
        "0");
  }

  @Test
  void aMissingDatabaseIsRejected() throws IOException {
    rejected("missing --db", "--queries", validQueries().toString());
  }

  @Test
  void anAbsentDatabaseIsRejected() throws IOException {
    Path absent = directory.resolve("absent.lbdb");
    rejected(
        "the database " + absent + " does not exist",
        "--db",
        absent.toString(),
        "--queries",
        validQueries().toString());
  }

  @Test
  void unknownModesAreRejectedWithTheAcceptedModes() throws IOException {
    for (String mode : List.of("verify", "fast", "interpreted,verify")) {
      rejected(
          "--modes accepts interpreted, eager, tiered and adaptive",
          "--db",
          db(),
          "--queries",
          validQueries().toString(),
          "--modes",
          mode);
    }
  }

  @Test
  void adaptiveModeIsAccepted() throws IOException {
    RunnerOptions options =
        RunnerOptions.parse(
            new String[] {
              "--db",
              db(),
              "--queries",
              validQueries().toString(),
              "--modes",
              "interpreted,eager,adaptive"
            },
            directory,
            "stamp");
    assertEquals(
        List.of(
            CodegenOptions.Mode.INTERPRETED,
            CodegenOptions.Mode.EAGER,
            CodegenOptions.Mode.ADAPTIVE),
        options.modes());
  }

  @Test
  void malformedValuesAreRejected() throws IOException {
    String queries = validQueries().toString();
    List<String[]> cases =
        List.of(
            new String[] {"--forks", "zero"},
            new String[] {"--forks", "0"},
            new String[] {"--warmup-min", "1"},
            new String[] {"--warmup-max", "-5s"},
            new String[] {"--warmup-min", "30s"},
            new String[] {"--window", "0"},
            new String[] {"--spread", "-0.1"},
            new String[] {"--spread", "much"},
            new String[] {"--runs", "1.5"},
            new String[] {"--measure-max", "0s"},
            new String[] {"--fork-timeout", "ten"},
            new String[] {"--threads", "-1"},
            new String[] {"--memory-budget", "lots"},
            new String[] {"--query-memory-limit", "0"},
            new String[] {"--query-memory-limit", "-1g"},
            new String[] {"--cpus", "3-1"},
            new String[] {"--cpus", "a"},
            new String[] {"--modes", "eager,eager"},
            new String[] {"--clients", "0"},
            new String[] {"--clients", "-2"},
            new String[] {"--seed", "-1"},
            new String[] {"--load-measure", "0s"},
            new String[] {"--unknown", "1"});
    for (String[] option : cases) {
      Run run = run(directory, "--db", db(), "--queries", queries, option[0], option[1]);
      assertEquals(2, run.exitCode(), String.join(" ", option) + ": " + run.err());
      assertTrue(run.err().startsWith("ladybug4j-bench: "), run.err());
      if (option[0].equals("--query-memory-limit")) {
        assertTrue(run.err().contains("--query-memory-limit"), run.err());
      }
    }
    Run trailing = run(directory, "--db", db(), "--queries", queries, "--runs");
    assertEquals(2, trailing.exitCode());
    assertTrue(trailing.err().contains("--runs needs a value"), trailing.err());
  }

  @Test
  void sizesAndTimesTakeTheirUnits() {
    assertEquals(512L << 20, RunnerOptions.size("--memory-budget", "512m"));
    assertEquals(8L << 30, RunnerOptions.size("--memory-budget", "8G"));
    assertEquals(4096, RunnerOptions.size("--memory-budget", "4k"));
    assertEquals(1000, RunnerOptions.size("--memory-budget", "1000"));
    assertEquals(Duration.ofMillis(500), RunnerOptions.duration("--x", "500ms", false));
    assertEquals(Duration.ofSeconds(20), RunnerOptions.duration("--x", "20s", false));
    assertEquals(Duration.ofMinutes(2), RunnerOptions.duration("--x", "2m", false));
    assertEquals(List.of(0, 1, 2, 3, 8), CpuList.expand("0-3,8"));
  }

  // Query file

  @Test
  void inlineAndPathQueriesAreReadInFileOrder() throws IOException {
    Files.createDirectories(directory.resolve("queries"));
    Files.writeString(directory.resolve("queries/q2.cypher"), "MATCH (p:Person)\nRETURN p.ID\n");
    QueryFile file =
        QueryFile.read(
            queries(
                "{\"name\": \"first\", \"cypher\": \"MATCH (t:Tag) RETURN t.name\"},"
                    + "{\"name\": \"second\", \"path\": \"queries/q2.cypher\","
                    + " \"parameters\": {\"id\": 42}}"));
    assertEquals(2, file.entries().size());
    assertEquals("first", file.entries().get(0).name());
    assertEquals("MATCH (t:Tag) RETURN t.name", file.entries().get(0).cypher());
    assertTrue(file.entries().get(0).parameters().isEmpty());
    assertEquals("second", file.entries().get(1).name());
    assertEquals("MATCH (p:Person)\nRETURN p.ID", file.entries().get(1).cypher());
    assertEquals(42L, file.entries().get(1).parameters().get("id"));
  }

  @Test
  void typedParameterValues() throws IOException {
    QueryFile file =
        QueryFile.read(
            queries(
                "{\"name\": \"typed\", \"cypher\": \"RETURN $id, $name, $flag, $none, $since\","
                    + " \"parameters\": {\"id\": 42, \"name\": \"Ann\", \"flag\": true,"
                    + " \"none\": null, \"since\": {\"date\": \"2011-01-01\"}}},"
                    + "{\"name\": \"fraction\", \"cypher\": \"RETURN $x\","
                    + " \"parameters\": {\"x\": 0.5}}"));
    QueryFile.Entry typed = file.entries().get(0);
    assertEquals(null, typed.unmappable());
    assertEquals(
        QueryParameters.empty()
            .withInt64("id", 42)
            .withString("name", "Ann")
            .withBool("flag", true)
            .withNull("none")
            .withDate("since", LocalDate.of(2011, 1, 1)),
        BenchmarkParameters.values(typed.parameters()));
    assertTrue(file.entries().get(1).unmappable().contains("parameter x"));
  }

  @Test
  void invalidEntriesAreRejectedNamingTheEntry() throws IOException {
    List<String[]> cases =
        List.of(
            new String[] {
              "{\"name\": \"dup\", \"cypher\": \"RETURN 1\"}, {\"name\": \"dup\", \"cypher\":"
                  + " \"RETURN 2\"}",
              "query entry 2 'dup' repeats the name 'dup'"
            },
            new String[] {
              "{\"name\": \"\", \"cypher\": \"RETURN 1\"}", "query entry 1 has an empty name"
            },
            new String[] {"{\"cypher\": \"RETURN 1\"}", "query entry 1 has an empty name"},
            new String[] {
              "{\"name\": \"both\", \"cypher\": \"RETURN 1\", \"path\": \"x.cypher\"}",
              "query entry 1 'both' must have exactly one of cypher and path"
            },
            new String[] {
              "{\"name\": \"neither\"}",
              "query entry 1 'neither' must have exactly one of cypher and path"
            },
            new String[] {
              "{\"name\": \"lost\", \"path\": \"missing/q.cypher\"}",
              "query entry 1 'lost' names the path " + directory.resolve("missing/q.cypher")
            });
    for (String[] entry : cases) {
      Path file = queries(entry[0]);
      Run run = run(directory, "--db", db(), "--queries", file.toString());
      assertEquals(2, run.exitCode(), run.err());
      assertTrue(run.err().contains(entry[1]), run.err());
    }
    Files.writeString(directory.resolve("broken.json"), "{\"schema\": ");
    Run broken =
        run(directory, "--db", db(), "--queries", directory.resolve("broken.json").toString());
    assertEquals(2, broken.exitCode());
    assertTrue(broken.err().contains("is not valid JSON"), broken.err());
  }

  // Measurement-only engine options

  private static final Map<String, List<String>> ENGINE_OPTION_VALUES =
      Map.ofEntries(
          Map.entry("region.chunkBytes", List.of("1048576", "4194304")),
          Map.entry("join.chunkShift", List.of("12", "7")),
          Map.entry("join.hashPartitionBits", List.of("6", "9")),
          Map.entry("join.directDensity", List.of("8", "0")),
          Map.entry("join.directEnabled", List.of("false", "no")),
          Map.entry("join.vectorIdHash", List.of("true", "yes")),
          Map.entry("aggregate.directorySlots", List.of("1024", "1000")),
          Map.entry("codegen.tieredThreshold", List.of("10", "-1")),
          Map.entry("codegen.adaptiveTimeBudgetMillis", List.of("500", "-1")),
          Map.entry("codegen.warmUp", List.of("runs", "work")),
          Map.entry("codegen.stageSeed", List.of("false", "never")),
          Map.entry("codegen.vectorFlavors", List.of("false", "maybe")),
          Map.entry("scheduler.rowsPerWorker", List.of("8", "0")),
          Map.entry("scheduler.splitEveryNodeTable", List.of("true", "maybe")),
          Map.entry("execution.vectorCapacity", List.of("16384", "3000")),
          Map.entry("database.exclusiveReads", List.of("true", "yes")),
          Map.entry("work.directory", List.of("/tmp/ladybug4j-work", "relative/work")),
          Map.entry("work.stageProfiles", List.of("true", "maybe")),
          Map.entry("adjacency.temporal", List.of("eager:knows.ts,knows.since", "on")),
          Map.entry("graph.timeRespecting.sourceBatch", List.of("1", "-1")),
          Map.entry("graph.timeRespecting.resultForms", List.of("false", "maybe")),
          Map.entry("graph.timeRespecting.dominance", List.of("false", "maybe")),
          Map.entry("graph.parallelWalkSources", List.of("true", "maybe")),
          Map.entry("optimizer.rules", List.of("TimeRespectingOrderedSteps", "NoSuchRule")),
          Map.entry("optimizer.disabledRules", List.of("TopKBoundaryFlatten", "NoSuchRule")));

  @Test
  void everyAllowedEngineOptionIsAcceptedInArgumentOrder() throws IOException {
    assertEquals(new TreeSet<>(EngineOptions.NAMES), new TreeSet<>(ENGINE_OPTION_VALUES.keySet()));
    List<String> args =
        new ArrayList<>(List.of("--db", db(), "--queries", validQueries().toString()));
    for (String name : EngineOptions.NAMES) {
      args.add("--engine-option");
      args.add(name + "=" + ENGINE_OPTION_VALUES.get(name).getFirst());
    }
    RunnerOptions options = RunnerOptions.parse(args.toArray(String[]::new), directory, "stamp");
    assertEquals(EngineOptions.NAMES, List.copyOf(options.engineOptions().keySet()));
    assertEquals("1048576", options.engineOptions().get("region.chunkBytes"));
  }

  @Test
  void stageProfilesWithoutAWorkDirectoryAreRejected() throws IOException {
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                RunnerOptions.parse(
                    new String[] {
                      "--db",
                      db(),
                      "--queries",
                      validQueries().toString(),
                      "--engine-option",
                      "work.stageProfiles=true"
                    },
                    directory,
                    "stamp"));
    assertTrue(failure.getMessage().contains("needs work.directory"), failure.getMessage());
  }

  @Test
  void aMeasureMaximumShorterThanTheMinimumIsRejected() throws IOException {
    String queries = validQueries().toString();
    RunnerOptions options =
        RunnerOptions.parse(
            new String[] {"--db", db(), "--queries", queries, "--measure-min", "5s"},
            directory,
            "stamp");
    assertEquals(Duration.ofSeconds(5), options.measureMin());
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                RunnerOptions.parse(
                    new String[] {
                      "--db",
                      db(),
                      "--queries",
                      queries,
                      "--measure-min",
                      "5s",
                      "--measure-max",
                      "1s"
                    },
                    directory,
                    "stamp"));
    assertTrue(failure.getMessage().contains("--measure-min"), failure.getMessage());
  }

  @Test
  void anInvalidEngineOptionValueIsRejectedBeforeAnyWorker() throws IOException {
    String queries = validQueries().toString();
    for (String name : EngineOptions.NAMES) {
      String value = ENGINE_OPTION_VALUES.get(name).getLast();
      rejected(
          "--engine-option " + name + "=" + value + " is invalid",
          "--db",
          db(),
          "--queries",
          queries,
          "--engine-option",
          name + "=" + value);
    }
    rejected(
        "--engine-option needs <name>=<value>",
        "--db",
        db(),
        "--queries",
        queries,
        "--engine-option",
        "region.chunkBytes");
    rejected(
        "--engine-option join.chunkShift is given twice",
        "--db",
        db(),
        "--queries",
        queries,
        "--engine-option",
        "join.chunkShift=12",
        "--engine-option",
        "join.chunkShift=13");
  }

  @Test
  void theTemporalAdjacencyOptionTakesOffAutoOrAnEagerList() throws IOException {
    String queries = validQueries().toString();
    for (String value : List.of("off", "auto", "eager:knows.ts", "eager:knows.ts, rel.when")) {
      RunnerOptions options =
          RunnerOptions.parse(
              new String[] {
                "--db", db(), "--queries", queries, "--engine-option", "adjacency.temporal=" + value
              },
              directory,
              "stamp");
      assertEquals(Map.of("adjacency.temporal", value), options.engineOptions());
    }
    for (String value : List.of("OFF", "on", "eager", "eager:", "eager:knows", "eager:a.b,")) {
      rejected(
          "--engine-option adjacency.temporal=" + value + " is invalid",
          "--db",
          db(),
          "--queries",
          queries,
          "--engine-option",
          "adjacency.temporal=" + value);
    }
  }

  @Test
  void anUnknownEngineOptionNamesTheAllowedOnes() throws IOException {
    rejected(
        "unknown --engine-option buffer.pool; the allowed options are "
            + String.join(", ", EngineOptions.NAMES),
        "--db",
        db(),
        "--queries",
        validQueries().toString(),
        "--engine-option",
        "buffer.pool=1g");
  }

  // Help

  @Test
  void anInvalidClientCountNamesTheOption() throws IOException {
    rejected(
        "--clients must be at least 1, got 0",
        "--db",
        db(),
        "--queries",
        validQueries().toString(),
        "--clients",
        "0");
  }

  @Test
  void helpPrintsAndExitsZero() {
    Run run = run(directory, "--help");
    assertEquals(0, run.exitCode());
    assertEquals(RunnerOptions.HELP, run.out());
  }

  @Test
  void helpAndParserAgree() throws IOException {
    Set<String> named = new TreeSet<>();
    Matcher option = Pattern.compile("(?<![\\w-])--[a-z][a-z-]*").matcher(RunnerOptions.HELP);
    while (option.find()) {
      named.add(option.group());
    }
    assertEquals(new TreeSet<>(RunnerOptions.OPTIONS), named);
    String queries = validQueries().toString();
    for (String name : named) {
      List<String> args = new ArrayList<>(List.of("--db", db(), "--queries", queries));
      args.add(name);
      if (!name.equals("--help")
          && !name.equals("--one-worker-per-pipeline")
          && !name.equals("--no-execution-region")
          && !name.equals("--drop-page-cache")) {
        args.add(sampleValue(name));
      }
      RunnerOptions parsed = RunnerOptions.parse(args.toArray(String[]::new), directory, "stamp");
      assertEquals(name.equals("--help"), parsed.help(), name);
      assertEquals(name.equals("--one-worker-per-pipeline"), parsed.oneWorkerPerPipeline(), name);
      assertEquals(!name.equals("--no-execution-region"), parsed.executionRegion(), name);
      assertEquals(name.equals("--drop-page-cache"), parsed.dropPageCache(), name);
    }
  }

  private String sampleValue(String option) {
    return switch (option) {
      case "--db" -> db();
      case "--queries" -> directory.resolve("queries.json").toString();
      case "--modes" -> "interpreted,eager,tiered,adaptive";
      case "--warmup-min",
          "--warmup-max",
          "--measure-min",
          "--measure-max",
          "--fork-timeout",
          "--load-warmup",
          "--load-measure" ->
          "20s";
      case "--spread" -> "0.1";
      case "--memory-budget", "--query-memory-limit" -> "1g";
      case "--cpus" -> "0";
      case "--out" -> "out/result.json";
      case "--jvm-arg" -> "-Xss2m";
      case "--engine-option" -> "join.chunkShift=12";
      default -> "2";
    };
  }
}
