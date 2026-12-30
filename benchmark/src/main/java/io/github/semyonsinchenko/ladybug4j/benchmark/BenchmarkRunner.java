package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.Launcher;
import io.github.semyonsinchenko.ladybug4j.main.MainContracts;
import io.github.semyonsinchenko.ladybug4j.storage.FormatInspector;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * The standalone engine-boundary benchmark runner and the {@code Main-Class} of the benchmark jar.
 * As the controller it validates the arguments and the query file, inspects and hashes the
 * database, starts one fresh worker JVM per query, mode, and fork, one at a time, and writes one
 * {@code ladybug4j.benchmark-result/1} document atomically. In load mode ({@code --clients}) it
 * starts one worker JVM per mode instead and writes one {@code ladybug4j.load-result/1} document.
 * Started as {@code worker --spec <file> --out <file>} it is one such worker.
 */
public final class BenchmarkRunner {

  static final String RESULT_SCHEMA = "ladybug4j.benchmark-result/1";
  static final String LOAD_SCHEMA = "ladybug4j.load-result/1";

  private BenchmarkRunner() {}

  public static void main(String[] args) {
    if (args.length > 0 && args[0].equals("worker")) {
      System.exit(worker(Arrays.copyOfRange(args, 1, args.length)));
    }
    int code =
        run(
            args,
            Path.of("").toAbsolutePath(),
            System.out,
            System.err,
            options ->
                ProcessWorkerLauncher.forRunner(
                    options.cpus(), ProcessWorkerLauncher.workerJvmOptions(options.jvmArgs())));
    System.exit(code);
  }

  /** Runs one worker from its spec file and writes its outcome; returns the process exit code. */
  static int worker(String[] args) {
    if (args.length != 4 || !args[0].equals("--spec") || !args[2].equals("--out")) {
      System.err.println("usage: worker --spec <file> --out <file>");
      return 2;
    }
    Path out = Path.of(args[3]);
    try {
      Map<?, ?> json = (Map<?, ?>) MiniJson.parse(Files.readString(Path.of(args[1])));
      Map<String, Object> outcome =
          LoadSpec.isLoad(json)
              ? LoadWorker.run(LoadSpec.fromJson(json))
              : BenchmarkWorker.run(WorkerSpec.fromJson(json), out);
      JsonWriter.writeAtomically(out, outcome);
      return 0;
    } catch (IOException failure) {
      failure.printStackTrace();
      return 1;
    }
  }

  /**
   * The controller: returns the exit code, 0 when every query is ok or unsupported, 1 when one
   * failed, timed out, mismatched, or disagreed across modes, 2 for invalid arguments.
   */
  static int run(
      String[] args,
      Path workingDirectory,
      PrintStream out,
      PrintStream err,
      Function<RunnerOptions, WorkerLauncher> launchers) {
    return run(args, workingDirectory, out, err, launchers, PageCacheDrop.SYSTEM);
  }

  /** {@link #run} with {@code pageCache} as the drop of {@code --drop-page-cache}; for tests. */
  static int run(
      String[] args,
      Path workingDirectory,
      PrintStream out,
      PrintStream err,
      Function<RunnerOptions, WorkerLauncher> launchers,
      PageCacheDrop pageCache) {
    Instant startedAt = Instant.now();
    String stamp =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(startedAt);
    RunnerOptions options;
    QueryFile queries;
    Map<String, Object> database;
    try {
      options = RunnerOptions.parse(args, workingDirectory, stamp);
      if (options.help()) {
        out.print(RunnerOptions.HELP);
        return 0;
      }
      queries = QueryFile.read(options.queries());
      if (options.load()) {
        for (QueryFile.Entry query : queries.entries()) {
          if (query.unmappable() != null) {
            throw new IllegalArgumentException(
                "load mode cannot run query " + query.name() + ": " + query.unmappable());
          }
        }
      }
      if (options.cpus() != null) {
        ProcessWorkerLauncher.probePinning(options.cpus());
      }
      database = databaseFacts(options.database());
      if (options.dropPageCache()) {
        pageCache.probe();
      }
    } catch (IllegalArgumentException invalid) {
      err.println("ladybug4j-bench: " + invalid.getMessage());
      return 2;
    }
    try {
      return new Controller(options, queries, launchers.apply(options), pageCache, out)
          .run(startedAt, database);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  /** The database path, header storage version, size, and SHA-256. */
  static Map<String, Object> databaseFacts(Path path) {
    long storageVersion;
    try {
      storageVersion = FormatInspector.inspect(path).storageVersion();
    } catch (RuntimeException unreadable) {
      throw new IllegalArgumentException(
          "the database " + path + " cannot be read: " + unreadable.getMessage());
    }
    Map<String, Object> facts = new LinkedHashMap<>();
    facts.put("path", path.toString());
    facts.put("storageVersion", storageVersion);
    try {
      facts.put("sizeBytes", Files.size(path));
      facts.put("sha256", sha256(path));
    } catch (IOException failure) {
      throw new IllegalArgumentException("the database " + path + " cannot be read: " + failure);
    }
    return facts;
  }

  static String sha256(Path file) throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException missing) {
      throw new IllegalStateException(missing);
    }
    try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
      in.transferTo(OutputStream.nullOutputStream());
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  /** One run of the controller over validated inputs. */
  private static final class Controller {

    private final RunnerOptions options;
    private final QueryFile queries;
    private final WorkerLauncher launcher;
    private final PageCacheDrop pageCache;
    private final PrintStream out;
    private final Path workDirectory;
    private Integer forkProcessors;

    Controller(
        RunnerOptions options,
        QueryFile queries,
        WorkerLauncher launcher,
        PageCacheDrop pageCache,
        PrintStream out) {
      this.options = options;
      this.queries = queries;
      this.launcher = launcher;
      this.pageCache = pageCache;
      this.out = out;
      // One directory per result file: two cells writing results side by side,
      // such as one-worker and seven-worker cells, used to overwrite each other's fork outcomes.
      String outName = options.out().getFileName().toString();
      this.workDirectory =
          options
              .out()
              .getParent()
              .resolve("workers")
              .resolve(
                  outName.endsWith(".json") ? outName.substring(0, outName.length() - 5) : outName);
    }

    int run(Instant startedAt, Map<String, Object> database) throws IOException {
      Files.createDirectories(workDirectory);
      if (options.load()) {
        return runLoad(startedAt, database);
      }
      List<Map<String, Object>> entries = new ArrayList<>();
      boolean failed = false;
      List<CodegenOptions.Mode> modes = options.modes();
      for (int q = 0; q < queries.entries().size(); q++) {
        QueryFile.Entry query = queries.entries().get(q);
        Map<CodegenOptions.Mode, List<Map<String, Object>>> forks = new LinkedHashMap<>();
        for (CodegenOptions.Mode mode : modes) {
          forks.put(mode, new ArrayList<>());
        }
        if (query.unmappable() == null) {
          for (int fork = 0; fork < options.forks(); fork++) {
            for (int m = 0; m < modes.size(); m++) {
              CodegenOptions.Mode mode = modes.get((m + q) % modes.size());
              forks.get(mode).add(runFork(q, query, mode, fork));
            }
          }
        }
        List<Map<String, Object>> queryEntries = new ArrayList<>();
        for (CodegenOptions.Mode mode : modes) {
          queryEntries.add(
              query.unmappable() == null
                  ? merge(query.name(), mode, forks.get(mode))
                  : unmappable(query, mode));
        }
        Boolean consistent = consistency(queryEntries);
        for (Map<String, Object> entry : queryEntries) {
          entry.put("consistentAcrossModes", consistent);
          String status = (String) entry.get("status");
          failed |= !status.equals("ok") && !status.equals("unsupported");
          out.println(summaryLine(entry));
        }
        failed |= Boolean.FALSE.equals(consistent);
        entries.addAll(queryEntries);
      }
      Map<String, Object> document = document(startedAt, database, entries);
      JsonWriter.writeAtomically(options.out(), document);
      out.println("Results written to " + options.out());
      return failed ? 1 : 0;
    }

    private Map<String, Object> runFork(
        int queryIndex, QueryFile.Entry query, CodegenOptions.Mode mode, int fork)
        throws IOException {
      WorkerSpec spec =
          new WorkerSpec(
              queryIndex,
              query.name(),
              query.cypher(),
              query.parameters(),
              mode,
              fork,
              options.database(),
              options.threads(),
              options.memoryBudgetBytes(),
              options.queryMemoryLimitBytes(),
              options.oneWorkerPerPipeline(),
              options.executionRegion(),
              options.warmupMin(),
              options.warmupMax(),
              options.window(),
              options.spread(),
              options.runs(),
              options.measureMin(),
              options.measureMax(),
              options.recordings() == null
                  ? null
                  : options
                      .recordings()
                      .resolve(
                          recordingName(query.name())
                              + "-"
                              + WorkerSpec.modeName(mode)
                              + "-f"
                              + (fork + 1)
                              + ".jfr"),
              options.engineOptions(),
              options.coldRepeats() > 0,
              options.series());
      String base = "q" + (queryIndex + 1) + "-" + WorkerSpec.modeName(mode) + "-fork" + (fork + 1);
      Path specFile = workDirectory.resolve(base + "-spec.json");
      Path outcomeFile = workDirectory.resolve(base + "-outcome.json");
      Path logFile = workDirectory.resolve(base + ".log");
      Files.deleteIfExists(outcomeFile);
      JsonWriter.writeAtomically(specFile, spec.toJson());
      WorkerLauncher.Ended ended = launchFork(specFile, outcomeFile, logFile);
      Map<String, Object> outcome = readOutcome(outcomeFile);
      if (outcome != null && outcome.get("cold") instanceof Map<?, ?> cold) {
        @SuppressWarnings("unchecked")
        Map<String, Object> coldRecord = (Map<String, Object>) cold;
        coldRecord.put("spawnToExitNanos", ended.spawnToExitNanos());
        // The kernel's own process start time has a one-second boot-time error on Linux, so the
        // start is the controller's spawn instant, on the same wall clock as the worker's.
        coldRecord.put(
            "processStartToOpenNanos",
            coldRecord.get("openEpochNanos") instanceof Number open
                ? open.longValue() - ended.spawnedEpochNanos()
                : null);
      }
      if (ended.timedOut()) {
        Map<String, Object> timeout = new LinkedHashMap<>();
        timeout.put("status", "timeout");
        timeout.put("message", "stopped after the fork timeout of " + options.forkTimeout());
        timeout.put("cold", outcome == null ? null : outcome.get("cold"));
        return timeout;
      }
      if (outcome == null || "running".equals(outcome.get("status"))) {
        Map<String, Object> died = new LinkedHashMap<>();
        died.put("status", "failed");
        died.put(
            "message",
            "the worker exited with code "
                + ended.exitCode()
                + " without a result: "
                + tail(logFile));
        died.put("cold", outcome == null ? null : outcome.get("cold"));
        return died;
      }
      if (outcome.get("availableProcessors") instanceof Number processors) {
        forkProcessors = processors.intValue();
      }
      return outcome;
    }

    /** Starts one worker, after dropping the page cache when {@code --drop-page-cache} asks. */
    private WorkerLauncher.Ended launchFork(Path specFile, Path outcomeFile, Path logFile)
        throws IOException {
      if (options.dropPageCache()) {
        pageCache.drop();
      }
      return launcher.launch(specFile, outcomeFile, logFile, options.forkTimeout());
    }

    /** Load mode: one worker JVM per mode, one after another, and the load document. */
    private int runLoad(Instant startedAt, Map<String, Object> database) throws IOException {
      List<String> names = new ArrayList<>();
      List<String> cyphers = new ArrayList<>();
      List<Map<String, Object>> parameters = new ArrayList<>();
      for (QueryFile.Entry query : queries.entries()) {
        names.add(query.name());
        cyphers.add(query.cypher());
        parameters.add(query.parameters());
      }
      List<Map<String, Object>> runs = new ArrayList<>();
      boolean failed = false;
      for (CodegenOptions.Mode mode : options.modes()) {
        LoadSpec spec =
            new LoadSpec(
                names,
                cyphers,
                parameters,
                mode,
                options.database(),
                options.threads(),
                options.memoryBudgetBytes(),
                options.queryMemoryLimitBytes(),
                options.oneWorkerPerPipeline(),
                options.executionRegion(),
                options.clients(),
                options.seed(),
                options.loadWarmup(),
                options.loadMeasure(),
                options.engineOptions());
        String base = "load-" + WorkerSpec.modeName(mode);
        Path specFile = workDirectory.resolve(base + "-spec.json");
        Path outcomeFile = workDirectory.resolve(base + "-outcome.json");
        Path logFile = workDirectory.resolve(base + ".log");
        Files.deleteIfExists(outcomeFile);
        JsonWriter.writeAtomically(specFile, spec.toJson());
        WorkerLauncher.Ended ended = launchFork(specFile, outcomeFile, logFile);
        Map<String, Object> run = readOutcome(outcomeFile);
        if (ended.timedOut() || run == null) {
          run = new LinkedHashMap<>();
          run.put("mode", WorkerSpec.modeName(mode));
          run.put("status", ended.timedOut() ? "timeout" : "failed");
          run.put(
              "message",
              ended.timedOut()
                  ? "stopped after the fork timeout of " + options.forkTimeout()
                  : "the worker exited with code "
                      + ended.exitCode()
                      + " without a result: "
                      + tail(logFile));
          for (String field :
              List.of(
                  "diagnosticId",
                  "measuredExecutions",
                  "executionsPerSecond",
                  "processCpuNanos",
                  "peakRssBytes",
                  "verificationNanos",
                  "windows",
                  "queries")) {
            run.put(field, null);
          }
        }
        String status = (String) run.get("status");
        failed |= !status.equals("ok");
        if (run.get("queries") instanceof List<?> entries) {
          for (Object entry : entries) {
            String queryStatus = (String) ((Map<?, ?>) entry).get("status");
            failed |= !queryStatus.equals("ok") && !queryStatus.equals("unsupported");
          }
        }
        out.println(loadSummaryLine(run));
        runs.add(run);
      }
      Map<String, Object> document = document(startedAt, database, List.of());
      document.put("schema", LOAD_SCHEMA);
      document.remove("queries");
      document.put("settings", loadSettings());
      document.put("runs", runs);
      JsonWriter.writeAtomically(options.out(), document);
      out.println("Results written to " + options.out());
      return failed ? 1 : 0;
    }

    private static String loadSummaryLine(Map<String, Object> run) {
      String line = "load [" + run.get("mode") + "]: " + run.get("status");
      if (run.get("executionsPerSecond") instanceof Number rate) {
        line +=
            String.format(
                Locale.ROOT,
                ", %.1f executions/s over %s executions",
                rate.doubleValue(),
                run.get("measuredExecutions"));
      } else if (run.get("message") != null) {
        line += ": " + run.get("message");
      }
      return line;
    }

    private Map<String, Object> loadSettings() {
      Map<String, Object> settings = new LinkedHashMap<>();
      settings.put("queries", options.queries().toString());
      List<Object> modes = new ArrayList<>();
      for (CodegenOptions.Mode mode : options.modes()) {
        modes.add(WorkerSpec.modeName(mode));
      }
      settings.put("modes", modes);
      settings.put("clients", options.clients());
      settings.put("seed", options.seed());
      settings.put("warmupNanos", options.loadWarmup().toNanos());
      settings.put("measureNanos", options.loadMeasure().toNanos());
      settings.put("forkTimeoutNanos", options.forkTimeout().toNanos());
      settings.put("cpus", options.cpus());
      return settings;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readOutcome(Path file) throws IOException {
      if (!Files.isRegularFile(file)) {
        return null;
      }
      try {
        return (Map<String, Object>) MiniJson.parse(Files.readString(file));
      } catch (IllegalArgumentException malformed) {
        return null;
      }
    }

    private static String tail(Path log) {
      try {
        if (!Files.isRegularFile(log)) {
          return "no output";
        }
        List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
        return String.join("\n", lines.subList(Math.max(0, lines.size() - 20), lines.size()));
      } catch (IOException | UncheckedIOException unreadable) {
        return "output unreadable";
      }
    }

    /** The entry of one query and mode over its forks' outcomes, in fork order. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> merge(
        String name, CodegenOptions.Mode mode, List<Map<String, Object>> forks) {
      Map<String, Object> entry = emptyEntry(name, mode);
      Map<String, Object> first = forks.getFirst();
      Map<String, Object> deciding = first;
      for (Map<String, Object> fork : forks) {
        if (!"ok".equals(fork.get("status"))) {
          deciding = fork;
          break;
        }
      }
      String status = (String) deciding.get("status");
      entry.put("status", status);
      entry.put("diagnosticId", deciding.get("diagnosticId"));
      entry.put("message", deciding.get("message"));
      if (status.equals("unsupported")) {
        return entry;
      }
      if (first.get("rows") != null) {
        entry.put("rows", first.get("rows"));
        entry.put("columnTypes", first.get("columnTypes"));
        entry.put("checksum", first.get("checksum"));
        entry.put("unorderedChecksum", first.get("unorderedChecksum"));
        boolean orderStable = true;
        for (Map<String, Object> fork : forks) {
          orderStable &= !Boolean.FALSE.equals(fork.get("orderStable"));
          orderStable &= first.get("checksum").equals(fork.get("checksum"));
          if (status.equals("ok")
              && (!first.get("rows").equals(fork.get("rows"))
                  || !first.get("unorderedChecksum").equals(fork.get("unorderedChecksum")))) {
            status = "mismatch";
            entry.put("status", status);
            entry.put("message", "forks of this query returned different results");
          }
        }
        entry.put("orderStable", orderStable);
      }
      entry.put("cold", perFork(forks, "cold"));
      entry.put("warmup", perFork(forks, "warmup"));
      entry.put("codegen", perFork(forks, "codegen"));
      entry.put("c2", perFork(forks, "c2"));
      entry.put("memory", perFork(forks, "memory"));
      entry.put("series", perFork(forks, "series"));
      entry.put("phaseSplit", perFork(forks, "phaseSplit"));
      entry.put("process", perFork(forks, "process"));
      entry.put("jit", perFork(forks, "jit"));
      entry.put("compilation", perFork(forks, "compilation"));
      entry.put("measuredWindow", perFork(forks, "measuredWindow"));
      entry.put("profiles", perFork(forks, "profiles"));
      boolean measured = true;
      for (Map<String, Object> fork : forks) {
        measured &= fork.get("measuredNanos") != null;
      }
      // Cold-only forks (--cold-repeats) measure no warm runs.
      if (status.equals("ok") && measured) {
        List<Long> times = new ArrayList<>();
        // Each process's own median beside the pooled statistics, so a query whose
        // JVMs settle into different steady states is visible.
        List<Object> forkMedians = new ArrayList<>();
        for (Map<String, Object> fork : forks) {
          List<Long> forkTimes = new ArrayList<>();
          for (Object time : (List<Object>) fork.get("measuredNanos")) {
            times.add(((Number) time).longValue());
            forkTimes.add(((Number) time).longValue());
          }
          forkMedians.add(Statistics.summarize(forkTimes).get("medianNanos"));
        }
        Map<String, Object> warm = Statistics.summarize(times);
        warm.put("forkMedianNanos", forkMedians);
        entry.put("warm", warm);
      }
      return entry;
    }

    /** A query name as a file name: anything but letters, digits, '.', '_' and '-' becomes '_'. */
    private static String recordingName(String name) {
      return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static List<Object> perFork(List<Map<String, Object>> forks, String field) {
      List<Object> values = new ArrayList<>();
      boolean any = false;
      for (Map<String, Object> fork : forks) {
        values.add(fork.get(field));
        any |= fork.get(field) != null;
      }
      return any ? values : null;
    }

    /** A query with a parameter value of no supported type, reported without forking. */
    private static Map<String, Object> unmappable(QueryFile.Entry query, CodegenOptions.Mode mode) {
      Map<String, Object> entry = emptyEntry(query.name(), mode);
      entry.put("status", "unsupported");
      entry.put("diagnosticId", MainContracts.CLIENT_PARAMETER_TYPES.diagnosticId());
      entry.put("message", query.unmappable());
      return entry;
    }

    private static Map<String, Object> emptyEntry(String name, CodegenOptions.Mode mode) {
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("name", name);
      entry.put("mode", WorkerSpec.modeName(mode));
      entry.put("status", null);
      entry.put("diagnosticId", null);
      entry.put("message", null);
      entry.put("rows", null);
      entry.put("columnTypes", null);
      entry.put("checksum", null);
      entry.put("unorderedChecksum", null);
      entry.put("orderStable", null);
      entry.put("consistentAcrossModes", null);
      entry.put("cold", null);
      entry.put("warmup", null);
      entry.put("warm", null);
      entry.put("codegen", null);
      entry.put("c2", null);
      entry.put("memory", null);
      entry.put("series", null);
      entry.put("phaseSplit", null);
      entry.put("process", null);
      entry.put("jit", null);
      entry.put("compilation", null);
      entry.put("measuredWindow", null);
      entry.put("profiles", null);
      return entry;
    }

    /**
     * Whether the measured modes of one query agree on row count and order-insensitive checksum;
     * null when fewer than two modes were measured.
     */
    private Boolean consistency(List<Map<String, Object>> entries) {
      Map<String, Object> reference = null;
      boolean consistent = true;
      int measured = 0;
      for (Map<String, Object> entry : entries) {
        if (entry.get("rows") == null || !"ok".equals(entry.get("status"))) {
          continue;
        }
        measured++;
        if (reference == null) {
          reference = entry;
        } else {
          consistent &=
              reference.get("rows").equals(entry.get("rows"))
                  && reference.get("unorderedChecksum").equals(entry.get("unorderedChecksum"));
        }
      }
      return measured < 2 ? null : consistent;
    }

    private static String summaryLine(Map<String, Object> entry) {
      String line = entry.get("name") + " [" + entry.get("mode") + "]: " + entry.get("status");
      if (entry.get("warm") instanceof Map<?, ?> warm) {
        double median = ((Number) warm.get("medianNanos")).doubleValue() / 1e6;
        line +=
            String.format(Locale.ROOT, ", median %.3f ms over %s runs", median, warm.get("runs"));
      } else if (entry.get("diagnosticId") != null) {
        line += " (" + entry.get("diagnosticId") + ")";
      } else if (entry.get("message") != null) {
        line += ": " + entry.get("message");
      }
      if (Boolean.FALSE.equals(entry.get("consistentAcrossModes"))) {
        line += ", results differ between modes";
      }
      return line;
    }

    private Map<String, Object> document(
        Instant startedAt, Map<String, Object> database, List<Map<String, Object>> entries) {
      Map<String, Object> document = new LinkedHashMap<>();
      document.put("schema", RESULT_SCHEMA);
      document.put("engine", "ladybug4j");
      document.put("engineVersion", Launcher.version());
      document.put("startedAt", startedAt.toString());
      document.put("settings", settings());
      Map<String, Object> engineOptions = new LinkedHashMap<>();
      engineOptions.put("threads", options.threads() > 0 ? options.threads() : forkProcessors);
      long budget =
          options.memoryBudgetBytes() > 0
              ? options.memoryBudgetBytes()
              : DatabaseOptions.defaultMemoryBudgetBytes();
      engineOptions.put("memoryBudgetBytes", budget);
      // The effective limit: with no --query-memory-limit, a query may use the whole budget.
      engineOptions.put(
          "queryMemoryLimitBytes",
          options.queryMemoryLimitBytes() > 0
              ? Math.min(options.queryMemoryLimitBytes(), budget)
              : budget);
      engineOptions.put("oneWorkerPerPipeline", options.oneWorkerPerPipeline());
      engineOptions.put("executionRegion", options.executionRegion());
      // Measurement-only settings; empty in a normal run.
      engineOptions.put(
          "measurementOptions", new LinkedHashMap<String, Object>(options.engineOptions()));
      document.put("engineOptions", engineOptions);
      Map<String, Object> jvm = new LinkedHashMap<>();
      jvm.put("version", System.getProperty("java.runtime.version"));
      jvm.put("vendor", System.getProperty("java.vm.vendor"));
      jvm.put("flags", ProcessWorkerLauncher.workerJvmOptions(options.jvmArgs()));
      document.put("jvm", jvm);
      Map<String, Object> os = new LinkedHashMap<>();
      os.put("name", System.getProperty("os.name"));
      os.put("version", System.getProperty("os.version"));
      os.put("arch", System.getProperty("os.arch"));
      document.put("os", os);
      document.put(
          "machine",
          MachineFacts.collect(MachineFacts.PROC_CPUINFO, MachineFacts.SYS_CPU, options.cpus()));
      document.put("database", database);
      document.put("queries", entries);
      return document;
    }

    private Map<String, Object> settings() {
      Map<String, Object> settings = new LinkedHashMap<>();
      settings.put("queries", options.queries().toString());
      List<Object> modes = new ArrayList<>();
      for (CodegenOptions.Mode mode : options.modes()) {
        modes.add(WorkerSpec.modeName(mode));
      }
      settings.put("modes", modes);
      settings.put("forks", options.forks());
      settings.put("warmupMinNanos", options.warmupMin().toNanos());
      settings.put("warmupMaxNanos", options.warmupMax().toNanos());
      settings.put("window", options.window());
      settings.put("spread", options.spread());
      settings.put("runs", options.runs());
      settings.put("measureMinNanos", options.measureMin().toNanos());
      settings.put("measureMaxNanos", options.measureMax().toNanos());
      settings.put("forkTimeoutNanos", options.forkTimeout().toNanos());
      settings.put("cpus", options.cpus());
      settings.put(
          "recordings", options.recordings() == null ? null : options.recordings().toString());
      settings.put("dropPageCache", options.dropPageCache());
      settings.put("coldRepeats", options.coldRepeats());
      settings.put("series", options.series());
      return settings;
    }
  }
}
