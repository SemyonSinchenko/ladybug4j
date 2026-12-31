package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The validated options of one benchmark run. Parsing opens nothing and starts nothing; a failure
 * is an {@link IllegalArgumentException} the runner reports with exit code 2.
 *
 * @param database the database file
 * @param queries the query file
 * @param modes the execution modes, in the order of the first query
 * @param forks the fresh JVMs per query and mode
 * @param warmupMin the minimum warm-up time of a fork
 * @param warmupMax the maximum warm-up time of a fork
 * @param window the warm-up runs whose spread decides stability
 * @param spread the largest relative spread {@code (max - min) / median} of a stable window
 * @param runs the measured executions of a fork
 * @param measureMin the minimum measurement time of a fork, besides the runs
 * @param measureMax the maximum measurement time of a fork
 * @param forkTimeout the time after which a fork is stopped
 * @param threads the engine's workers per query; 0 for the engine default
 * @param memoryBudgetBytes the engine's memory budget; 0 for the engine default
 * @param queryMemoryLimitBytes the engine's per-query memory limit; 0 for the engine default, no
 *     per-query limit
 * @param oneWorkerPerPipeline whether every pipeline runs one worker on a database of {@code
 *     threads} scheduler threads ({@code ExecutionOptions.singleWorkerPipelines})
 * @param executionRegion whether execution governors use one region per execution, the engine
 *     default; {@code --no-execution-region} gives each owner its own arena ({@code
 *     ExecutionOptions.executionRegion})
 * @param clients the load-mode client count; 0 runs the measurement mode
 * @param seed the load-mode client order seed ({@link ClientOrder})
 * @param loadWarmup the load-mode warm-up time
 * @param loadMeasure the load-mode measurement time
 * @param cpus the Linux CPU list every fork is restricted to, or null
 * @param out the result document path
 * @param jvmArgs extra options of every fork JVM, in order
 * @param recordings the directory of one flight recording per fork; null records none
 * @param engineOptions the measurement-only engine options of {@link EngineOptions}, validated, in
 *     argument order
 * @param dropPageCache whether the operating system page cache is synced and dropped before every
 *     fork ({@code --drop-page-cache}); the controller checks once before any fork that it can drop
 *     it
 * @param coldRepeats the cold-only forks per query and mode ({@code --cold-repeats}); 0 when off.
 *     When set, {@code forks} equals it and every fork stops after its cold run
 * @param series the timed executions of every fork after its cold run, without warm-up or stop rule
 *     ({@code --series}); 0 when off
 * @param help whether only the help was asked for
 */
record RunnerOptions(
    Path database,
    Path queries,
    List<CodegenOptions.Mode> modes,
    int forks,
    Duration warmupMin,
    Duration warmupMax,
    int window,
    double spread,
    int runs,
    Duration measureMin,
    Duration measureMax,
    Duration forkTimeout,
    int threads,
    long memoryBudgetBytes,
    long queryMemoryLimitBytes,
    boolean oneWorkerPerPipeline,
    boolean executionRegion,
    int clients,
    long seed,
    Duration loadWarmup,
    Duration loadMeasure,
    String cpus,
    Path out,
    List<String> jvmArgs,
    Path recordings,
    Map<String, String> engineOptions,
    boolean dropPageCache,
    int coldRepeats,
    int series,
    boolean help) {

  /** Every option the runner accepts; the help names each of them. */
  static final List<String> OPTIONS =
      List.of(
          "--db",
          "--queries",
          "--modes",
          "--forks",
          "--warmup-min",
          "--warmup-max",
          "--window",
          "--spread",
          "--runs",
          "--measure-min",
          "--measure-max",
          "--fork-timeout",
          "--threads",
          "--memory-budget",
          "--query-memory-limit",
          "--one-worker-per-pipeline",
          "--no-execution-region",
          "--clients",
          "--seed",
          "--load-warmup",
          "--load-measure",
          "--cpus",
          "--out",
          "--jvm-arg",
          "--jfr",
          "--engine-option",
          "--drop-page-cache",
          "--cold-repeats",
          "--series",
          "--help");

  /**
   * The warm-up and measurement options that {@code --cold-repeats} and {@code --series} replace.
   */
  private static final List<String> WARM_OPTIONS =
      List.of(
          "--warmup-min",
          "--warmup-max",
          "--window",
          "--spread",
          "--runs",
          "--measure-min",
          "--measure-max");

  /**
   * The help text before {@link #renderHelp}; its defaults and limits in braces, such as {@code
   * {forks}}, come from {@link HarnessConfig}.
   */
  private static final String HELP_TEMPLATE =
      """
      Usage: ladybug4j-bench --db <database> --queries <file> [options]

      Measures queries on a Ladybug database, warm and cold, and writes one JSON
      result file. Every query runs in a fresh Java process per mode and fork;
      results are read to the end and checked on every run.

      Options:
        --db <path>              Database file to read. Required.
        --queries <file>         Query file, see below. Required.
        --modes <list>           Execution modes, comma-separated: interpreted,
                                 eager, tiered. Default: interpreted.
        --forks <n>              Fresh processes per query and mode. Default: {forks}.
        --warmup-min <time>      Shortest warm-up. Default: {warmupMin}.
        --warmup-max <time>      Longest warm-up. Default: {warmupMax}.
        --window <n>             Recent warm-up runs checked for stability.
                                 Default: {window}.
        --spread <fraction>      Warm-up is stable when (max - min) / median of
                                 the recent runs is at most this, and Java
                                 compiled code for at most {quietCompilationMillis} ms in the last
                                 {quietSpanSeconds} seconds. Default: {spread}.
        --runs <n>               Measured runs per process. Default: {runs}.
        --measure-min <time>     Keep measuring at least this long, even after
                                 --runs runs. Default: {measureMin}.
        --measure-max <time>     Longest measurement per process. Default: {measureMax}.
        --fork-timeout <time>    Stop a process that takes longer. Default: {forkTimeout}.
        --threads <n>            Worker threads per query; 0 uses every
                                 available CPU. Default: 0.
        --memory-budget <size>   Memory for the database, such as 512m or 8g.
                                 Default: 80% of available memory.
        --query-memory-limit <size>
                                 Most memory one query may use, such as 20g.
                                 Default: the whole --memory-budget.
        --one-worker-per-pipeline
                                 Run each part of a query on one worker while
                                 the --threads worker threads still exist. For
                                 measurements only.
        --no-execution-region    Free each query's memory piece by piece instead
                                 of all at once when the query ends. For
                                 measurements only.
        --clients <n>            Load mode: run all queries at once from n
                                 connections, see below. Default: off.
        --seed <n>               Load mode: the seed of each connection's query
                                 order. Default: {seed}.
        --load-warmup <time>     Load mode: time before measuring. Default: {loadWarmup}.
        --load-measure <time>    Load mode: time measured. Default: {loadMeasure}.
        --cpus <list>            Run only on these CPUs, such as 0-3,8 (Linux).
                                 Default: no restriction.
        --out <file>             Result file. Default:
                                 build/perf/<date-time>-bench/result.json.
        --jvm-arg <option>       Extra Java option for every process; repeatable.
        --jfr <dir>              Record every process with Java Flight Recorder
                                 into <dir>, one file per query, mode and
                                 process. Recorded timings are slower; do not
                                 compare them with unrecorded runs.
        --engine-option <name>=<value>
                                 Change an internal engine setting; repeatable.
                                 For measurements only. Names:
                                 region.chunkBytes, join.chunkShift,
                                 join.hashPartitionBits, join.directDensity,
                                 join.directEnabled, join.vectorIdHash,
                                 aggregate.directorySlots,
                                 codegen.tieredThreshold,
                                 codegen.adaptiveTimeBudgetMillis,
                                 codegen.warmUp (share or runs),
                                 codegen.stageSeed,
                                 codegen.vectorFlavors,
                                 scheduler.rowsPerWorker,
                                 scheduler.splitEveryNodeTable,
                                 execution.vectorCapacity,
                                 database.exclusiveReads,
                                 work.directory (an absolute path),
                                 work.stageProfiles (needs work.directory),
                                 adjacency.temporal (off, auto or
                                 eager:<table.property,...>),
                                 graph.timeRespecting.sourceBatch,
                                 graph.timeRespecting.resultForms,
                                 graph.timeRespecting.dominance,
                                 graph.parallelWalkSources,
                                 optimizer.rules (rule names to switch on,
                                 comma-separated) and optimizer.disabledRules
                                 (rule names to switch off). The result file
                                 lists them under
                                 engineOptions.
        --drop-page-cache        Write cached file data to disk and empty the
                                 system's file cache before every process, so
                                 each process reads the database from disk.
                                 Needs root or sudo without a password. Not
                                 in load mode.
        --cold-repeats <n>       Start n fresh processes per query and mode that
                                 each time only the first run: no warm-up and no
                                 measured runs. Replaces --forks and the
                                 warm-up and measurement options.
        --series <n>             After the first run, time exactly n runs per
                                 process with no warm-up, and keep every time in
                                 order (at most {seriesLimit}). Replaces the warm-up and
                                 measurement options.
        --help                   Print this help and exit.

      Times take a unit: 500ms, 20s or 2m.

      Query file:
        {
          "schema": "ladybug4j.benchmark-queries/1",
          "queries": [
            {"name": "q01", "cypher": "MATCH (p:Person) RETURN count(*)"},
            {"name": "q02", "path": "queries/q02.cypher"},
            {"name": "q03", "cypher": "MATCH (p:Person {id: $id}) RETURN p.name",
             "parameters": {"id": 42}}
          ]
        }
      Names must be unique. A path is relative to the query file. Parameter
      values: a JSON integer, string, true/false, null, or {"date": "YYYY-MM-DD"}.

      Result file fields:
        schema, engine, engineVersion, startedAt, settings, engineOptions, jvm, os,
        machine, database, queries

      Each entry of queries, one per query and mode:
        name, mode, status, diagnosticId, message, rows, columnTypes, checksum,
        unorderedChecksum, orderStable, consistentAcrossModes, cold, warmup, warm,
        codegen, c2, memory, series, phaseSplit, process, jit, compilation,
        measuredWindow, profiles

      status is ok, unsupported, failed, timeout or mismatch. cold and warmup list
      one entry per process. cold gives the first run of each process:
      openNanos, prepareNanos, firstExecutionNanos (until all results were
      read), firstBatchNanos (until the first result batch arrived), totalNanos,
      openEpochNanos (the clock time just before the database opens, in
      nanoseconds since 1970), processStartToOpenNanos (from starting the
      process until just before the database opens) and spawnToExitNanos (from
      starting the process until it ended). warmup gives runs, nanos, stable, unstableBecause
      (spread, compilation or both, when warm-up hit --warmup-max) and
      compilationMillis, the time Java spent compiling code during warm-up.
      warm holds runs, medianNanos, p95Nanos, meanNanos and
      minNanos over the measured runs of all processes, and forkMedianNanos, the
      median of each process. memory lists one entry per
      process: peakRssBytes, heapAllocatedBytesPerExecution, gcCount,
      gcTimeMillis, nativeReservedBytes, ownersPerExecution,
      arenaClosesPerExecution, morselsPerExecution, contextSwitchesPerExecution,
      arenaCensusPerExecution and region over the measured runs (peakRssBytes over
      the whole process; no region with --no-execution-region). Facts that are not
      known are null. arenaClosesPerExecution counts the query's own memory only;
      arenaCensusPerExecution counts every memory area of the database, one entry
      per area (pool, holderKind), reason and purpose, with opened and closed.

      series lists one entry per process: the time of every warm-up and measured
      run in order. With --series, there is no warm-up, and warm covers the
      whole series. With --cold-repeats, warm, warmup and series are null. executions counts them all, and the runs before
      warmupExecutions are warm-up. Above {seriesLimit} runs, the first {seriesComplete} are kept
      and {seriesComplete} of the rest are picked at random; sampled is then true, and
      index gives the number of each kept run.

      phaseSplit lists one entry per process: for each measured run, the time
      until the query started (startedNanos), until its first result batch
      arrived (firstBatchNanos), and until all results were read
      (drainedNanos), each counted from the start of the run.

      process lists one entry per process: voluntaryContextSwitches,
      involuntaryContextSwitches, minorPageFaults, majorPageFaults, peakThreads,
      safepoints and safepointNanos over the whole process, and the same counts
      over the measured runs only under measured. Context switches are added up
      over all threads; threadsRead says how many. On systems without these
      counters they are null.

      jit lists one entry per process, about the Java just-in-time compiler:
      deoptimizationCount and the {jitListed} most frequent deoptimizations (method,
      reason, count); the {jitListed} most compiled methods (method, count, and
      topTierCount for the optimizing compiler); failureCount and up to {jitListed}
      failures (method, message); and recompilationStorm, every method the
      optimizing compiler compiled more than {stormCompilations} times. A storm means that
      method's speed in this process is not reliable.

      compilation lists one entry per process: measuredMillis, the time Java
      spent compiling code during the measured runs, and measuredC2Compilations,
      the methods the optimizing compiler compiled then. Above zero, the
      compiler may have shared the CPU with the measured runs.

      measuredWindow lists one entry per process: the wall-clock time when the
      measured runs started and ended (startEpochMillis, endEpochMillis), so a
      profile of the whole process can be cut to them; slowShare, the share of
      measured runs slower than {slowFactor} times that process's median; and
      longestSlowStreak, the most such runs in a row.

      c2 lists one entry per process: the optimizing compiler's compilations of
      generated query code per phase (cold, warmup, measured),
      firstNanosFromForkStart, and two lists over the whole process:
      stageMethods, every compilation of a generated method (method, level, osr,
      succeeded, codeSize, inlinedBytes, durationNanos, endNanosFromForkStart), and
      regionCompiles, every compile request of a query region (pipelineId,
      firstOperatorId, cacheStatus, generated, classBytes, renderNanos,
      compileNanos, queueWaitNanos, endNanosFromForkStart). With --series, series
      also gives startNanosFromForkStart, the start of each run on the same clock.

      profiles lists one entry per process: the query profile (run, profile) of
      the first run, then of the first measured run, or with --series of runs 1,
      5, 20 and the last. Each profile is text: one line per operator with its
      counters.

      Load mode (--clients):
        One process per mode opens the database once. Each connection runs the
        queries over and over in its own shuffled order until the warm-up and
        measurement times are over; every result is read to the end and checked.
        --forks, --runs, --warmup-min, --warmup-max, --window, --spread,
        --measure-min and --measure-max do not apply.

      Load result file fields:
        schema, engine, engineVersion, startedAt, settings, engineOptions, jvm, os,
        machine, database, runs

      Each entry of runs, one per mode:
        mode, status, diagnosticId, message, measuredExecutions,
        executionsPerSecond, processCpuNanos, peakRssBytes, verificationNanos,
        windows, queries

      Each entry of a run's queries:
        name, status, diagnosticId, message, rows, unorderedChecksum,
        measuredExecutions, executionsPerSecond, latency

      latency holds medianNanos, p95Nanos, p99Nanos, p999Nanos and maxNanos over
      the measured executions of all connections. verificationNanos is null
      here; the native runner lists its checking time per connection.

      windows splits the measurement into {loadWindowSeconds}-second parts (the last may be
      shorter): startNanos, nanos, executions and executionsPerSecond of the
      measured executions that ended in each part.

      Exit codes: 0 when every query is ok or unsupported; 1 when any query
      failed, timed out, returned different results between runs or between
      modes; 2 for invalid arguments.
      """;

  static final String HELP = renderHelp(HELP_TEMPLATE);

  /** {@code template} with every brace placeholder replaced by its harness configuration value. */
  static String renderHelp(String template) {
    Map<String, String> values = new LinkedHashMap<>();
    values.put("forks", Long.toString(HarnessConfig.integer("runner.default.forks")));
    values.put("warmupMin", helpTime("runner.default.warmupMinMillis"));
    values.put("warmupMax", helpTime("runner.default.warmupMaxMillis"));
    values.put("window", Long.toString(HarnessConfig.integer("runner.default.windowRuns")));
    values.put("spread", Double.toString(HarnessConfig.number("runner.default.spread")));
    values.put("runs", Long.toString(HarnessConfig.integer("runner.default.runs")));
    values.put("measureMin", helpTime("runner.default.measureMinMillis"));
    values.put("measureMax", helpTime("runner.default.measureMaxMillis"));
    values.put("forkTimeout", helpTime("runner.default.forkTimeoutMillis"));
    values.put("seed", Long.toString(HarnessConfig.integer("runner.default.seed")));
    values.put("loadWarmup", helpTime("runner.default.loadWarmupMillis"));
    values.put("loadMeasure", helpTime("runner.default.loadMeasureMillis"));
    values.put(
        "quietCompilationMillis",
        Long.toString(HarnessConfig.integer("runner.warmup.quietCompilationMillis")));
    values.put(
        "quietSpanSeconds",
        Long.toString(HarnessConfig.millis("runner.warmup.quietSpanMillis").toSeconds()));
    values.put("seriesComplete", Integer.toString(ExecutionSeries.COMPLETE));
    values.put("seriesLimit", Integer.toString(ExecutionSeries.LIMIT));
    values.put("jitListed", Integer.toString(JitFacts.LISTED));
    values.put("stormCompilations", Integer.toString(JitFacts.STORM_COMPILATIONS));
    values.put("slowFactor", Double.toString(BenchmarkWorker.SLOW_MEDIAN_FACTOR));
    values.put(
        "loadWindowSeconds",
        Long.toString(HarnessConfig.millis("runner.load.throughputWindowMillis").toSeconds()));
    String help = template;
    for (Map.Entry<String, String> value : values.entrySet()) {
      help = help.replace("{" + value.getKey() + "}", value.getValue());
    }
    return help;
  }

  /** A time of the help: whole seconds as {@code 20s}, anything else as {@code 500ms}. */
  private static String helpTime(String key) {
    long millis = HarnessConfig.integer(key);
    return millis % 1000 == 0 ? millis / 1000 + "s" : millis + "ms";
  }

  RunnerOptions {
    modes = List.copyOf(modes);
    jvmArgs = List.copyOf(jvmArgs);
    engineOptions = Collections.unmodifiableMap(new LinkedHashMap<>(engineOptions));
  }

  /**
   * Parses {@code args}, resolving a relative output path against {@code workingDirectory} and a
   * default output under its {@code build/perf} with {@code stamp}.
   *
   * @throws IllegalArgumentException naming the missing, unknown, or malformed argument
   */
  static RunnerOptions parse(String[] args, Path workingDirectory, String stamp) {
    Path database = null;
    Path queries = null;
    List<CodegenOptions.Mode> modes = List.of(CodegenOptions.Mode.INTERPRETED);
    int forks = HarnessConfig.smallInteger("runner.default.forks");
    Duration warmupMin = HarnessConfig.millis("runner.default.warmupMinMillis");
    Duration warmupMax = HarnessConfig.millis("runner.default.warmupMaxMillis");
    int window = HarnessConfig.smallInteger("runner.default.windowRuns");
    double spread = HarnessConfig.number("runner.default.spread");
    int runs = HarnessConfig.smallInteger("runner.default.runs");
    Duration measureMin = HarnessConfig.millis("runner.default.measureMinMillis");
    Duration measureMax = HarnessConfig.millis("runner.default.measureMaxMillis");
    Duration forkTimeout = HarnessConfig.millis("runner.default.forkTimeoutMillis");
    int threads = 0;
    long memoryBudget = 0;
    long queryMemoryLimit = 0;
    boolean oneWorkerPerPipeline = false;
    boolean executionRegion = true;
    int clients = 0;
    long seed = HarnessConfig.integer("runner.default.seed");
    Duration loadWarmup = HarnessConfig.millis("runner.default.loadWarmupMillis");
    Duration loadMeasure = HarnessConfig.millis("runner.default.loadMeasureMillis");
    String cpus = null;
    Path out = null;
    List<String> jvmArgs = new ArrayList<>();
    Path recordings = null;
    List<String> engineOptions = new ArrayList<>();
    boolean dropPageCache = false;
    int coldRepeats = 0;
    int series = 0;
    List<String> given = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      String name = args[i];
      if (!OPTIONS.contains(name)) {
        throw new IllegalArgumentException("unknown option " + name + "; see --help");
      }
      if (name.equals("--help")) {
        return helpOnly();
      }
      given.add(name);
      if (name.equals("--drop-page-cache")) {
        dropPageCache = true;
        continue;
      }
      if (name.equals("--one-worker-per-pipeline")) {
        oneWorkerPerPipeline = true;
        continue;
      }
      if (name.equals("--no-execution-region")) {
        executionRegion = false;
        continue;
      }
      if (i + 1 >= args.length) {
        throw new IllegalArgumentException(name + " needs a value");
      }
      String value = args[++i];
      switch (name) {
        case "--db" -> database = Path.of(value);
        case "--queries" -> queries = Path.of(value);
        case "--modes" -> modes = modes(value);
        case "--forks" -> forks = positive(name, value);
        case "--warmup-min" -> warmupMin = duration(name, value, true);
        case "--warmup-max" -> warmupMax = duration(name, value, false);
        case "--window" -> window = positive(name, value);
        case "--spread" -> spread = fraction(name, value);
        case "--runs" -> runs = positive(name, value);
        case "--measure-min" -> measureMin = duration(name, value, true);
        case "--measure-max" -> measureMax = duration(name, value, false);
        case "--fork-timeout" -> forkTimeout = duration(name, value, false);
        case "--threads" -> threads = nonNegative(name, value);
        case "--memory-budget" -> memoryBudget = size(name, value);
        case "--query-memory-limit" -> queryMemoryLimit = size(name, value);
        case "--clients" -> clients = positive(name, value);
        case "--seed" -> seed = nonNegativeLong(name, value);
        case "--load-warmup" -> loadWarmup = duration(name, value, true);
        case "--load-measure" -> loadMeasure = duration(name, value, false);
        case "--cpus" -> cpus = CpuList.validate(value);
        case "--out" -> out = Path.of(value);
        case "--jvm-arg" -> jvmArgs.add(value);
        case "--jfr" -> recordings = Path.of(value);
        case "--engine-option" -> engineOptions.add(value);
        case "--cold-repeats" -> coldRepeats = positive(name, value);
        case "--series" -> series = positive(name, value);
        default -> throw new IllegalStateException("option " + name + " has no parser");
      }
    }
    if (database == null) {
      throw new IllegalArgumentException("missing --db: the database file to read");
    }
    if (!Files.isRegularFile(database)) {
      throw new IllegalArgumentException("the database " + database + " does not exist");
    }
    if (queries == null) {
      throw new IllegalArgumentException("missing --queries: the query file");
    }
    Map<String, String> validatedEngineOptions = EngineOptions.parse(engineOptions);
    if (warmupMax.compareTo(warmupMin) < 0) {
      throw new IllegalArgumentException(
          "--warmup-max " + warmupMax + " is shorter than --warmup-min " + warmupMin);
    }
    if (measureMax.compareTo(measureMin) < 0) {
      throw new IllegalArgumentException(
          "--measure-max " + measureMax + " is shorter than --measure-min " + measureMin);
    }
    if (dropPageCache && clients > 0) {
      throw new IllegalArgumentException(
          "--drop-page-cache does not apply in load mode (--clients)");
    }
    if (coldRepeats > 0 || series > 0) {
      String repeat = coldRepeats > 0 ? "--cold-repeats" : "--series";
      if (coldRepeats > 0 && series > 0) {
        throw new IllegalArgumentException("--cold-repeats and --series exclude each other");
      }
      if (clients > 0) {
        throw new IllegalArgumentException(repeat + " does not apply in load mode (--clients)");
      }
      if (coldRepeats > 0 && given.contains("--forks")) {
        throw new IllegalArgumentException(
            "--cold-repeats sets the number of processes; do not also give --forks");
      }
      for (String option : WARM_OPTIONS) {
        if (given.contains(option)) {
          throw new IllegalArgumentException(option + " does not apply with " + repeat);
        }
      }
      if (series > ExecutionSeries.LIMIT) {
        throw new IllegalArgumentException(
            "--series must be at most " + ExecutionSeries.LIMIT + ", got " + series);
      }
      if (coldRepeats > 0) {
        forks = coldRepeats;
      }
    }
    if (recordings != null) {
      recordings = workingDirectory.resolve(recordings).normalize();
      try {
        Files.createDirectories(recordings);
      } catch (IOException | UnsupportedOperationException failure) {
        throw new IllegalArgumentException(
            "--jfr " + recordings + " cannot be created: " + failure.getMessage());
      }
      if (!Files.isWritable(recordings)) {
        throw new IllegalArgumentException("--jfr " + recordings + " is not writable");
      }
    }
    if (out == null) {
      out = workingDirectory.resolve("build/perf").resolve(stamp + "-bench").resolve("result.json");
    } else if (!out.isAbsolute()) {
      out = workingDirectory.resolve(out);
    }
    return new RunnerOptions(
        database.toAbsolutePath(),
        queries.toAbsolutePath(),
        modes,
        forks,
        warmupMin,
        warmupMax,
        window,
        spread,
        runs,
        measureMin,
        measureMax,
        forkTimeout,
        threads,
        memoryBudget,
        queryMemoryLimit,
        oneWorkerPerPipeline,
        executionRegion,
        clients,
        seed,
        loadWarmup,
        loadMeasure,
        cpus,
        out.normalize(),
        jvmArgs,
        recordings,
        validatedEngineOptions,
        dropPageCache,
        coldRepeats,
        series,
        false);
  }

  private static RunnerOptions helpOnly() {
    return new RunnerOptions(
        null,
        null,
        List.of(),
        0,
        Duration.ZERO,
        Duration.ZERO,
        0,
        0,
        0,
        Duration.ZERO,
        Duration.ZERO,
        Duration.ZERO,
        0,
        0,
        0,
        false,
        true,
        0,
        0,
        Duration.ZERO,
        Duration.ZERO,
        null,
        null,
        List.of(),
        null,
        Map.of(),
        false,
        0,
        0,
        true);
  }

  private static List<CodegenOptions.Mode> modes(String value) {
    List<CodegenOptions.Mode> modes = new ArrayList<>();
    for (String part : value.split(",", -1)) {
      CodegenOptions.Mode mode =
          switch (part.strip().toLowerCase(Locale.ROOT)) {
            case "interpreted" -> CodegenOptions.Mode.INTERPRETED;
            case "eager" -> CodegenOptions.Mode.EAGER;
            case "tiered" -> CodegenOptions.Mode.TIERED;
            case "adaptive" -> CodegenOptions.Mode.ADAPTIVE;
            default ->
                throw new IllegalArgumentException(
                    "unknown mode '"
                        + part.strip()
                        + "'; --modes accepts interpreted, eager, tiered and adaptive");
          };
      if (modes.contains(mode)) {
        throw new IllegalArgumentException("--modes lists " + part.strip() + " twice");
      }
      modes.add(mode);
    }
    return modes;
  }

  private static int positive(String name, String value) {
    int number = integer(name, value);
    if (number < 1) {
      throw new IllegalArgumentException(name + " must be at least 1, got " + value);
    }
    return number;
  }

  private static int nonNegative(String name, String value) {
    int number = integer(name, value);
    if (number < 0) {
      throw new IllegalArgumentException(name + " must not be negative, got " + value);
    }
    return number;
  }

  private static long nonNegativeLong(String name, String value) {
    long number;
    try {
      number = Long.parseLong(value.strip());
    } catch (NumberFormatException malformed) {
      throw new IllegalArgumentException(name + " must be a whole number, got '" + value + "'");
    }
    if (number < 0) {
      throw new IllegalArgumentException(name + " must not be negative, got " + value);
    }
    return number;
  }

  /** Whether the options ask for load mode. */
  boolean load() {
    return clients > 0;
  }

  private static int integer(String name, String value) {
    try {
      return Integer.parseInt(value.strip());
    } catch (NumberFormatException malformed) {
      throw new IllegalArgumentException(name + " must be a whole number, got '" + value + "'");
    }
  }

  private static double fraction(String name, String value) {
    double number;
    try {
      number = Double.parseDouble(value.strip());
    } catch (NumberFormatException malformed) {
      throw new IllegalArgumentException(name + " must be a number, got '" + value + "'");
    }
    if (!(number >= 0) || Double.isInfinite(number)) {
      throw new IllegalArgumentException(name + " must be a number of at least 0, got " + value);
    }
    return number;
  }

  /** A time with a unit {@code ms}, {@code s}, or {@code m}; zero only when {@code zeroAllowed}. */
  static Duration duration(String name, String value, boolean zeroAllowed) {
    String text = value.strip().toLowerCase(Locale.ROOT);
    String unit;
    if (text.endsWith("ms")) {
      unit = "ms";
    } else if (text.endsWith("s")) {
      unit = "s";
    } else if (text.endsWith("m")) {
      unit = "m";
    } else {
      throw new IllegalArgumentException(
          name + " needs a time with a unit, such as 500ms, 20s or 2m; got '" + value + "'");
    }
    long amount;
    try {
      amount = Long.parseLong(text.substring(0, text.length() - unit.length()));
    } catch (NumberFormatException malformed) {
      throw new IllegalArgumentException(
          name + " needs a time with a unit, such as 500ms, 20s or 2m; got '" + value + "'");
    }
    if (amount < 0 || (amount == 0 && !zeroAllowed) || amount > 1_000_000_000L) {
      throw new IllegalArgumentException(name + " is out of range: " + value);
    }
    return switch (unit) {
      case "ms" -> Duration.ofMillis(amount);
      case "s" -> Duration.ofSeconds(amount);
      default -> Duration.ofMinutes(amount);
    };
  }

  /** A positive byte count, optionally with a binary suffix {@code k}, {@code m}, or {@code g}. */
  static long size(String name, String value) {
    String text = value.strip().toLowerCase(Locale.ROOT);
    int shift = 0;
    if (text.endsWith("k")) {
      shift = 10;
    } else if (text.endsWith("m")) {
      shift = 20;
    } else if (text.endsWith("g")) {
      shift = 30;
    }
    String digits = shift == 0 ? text : text.substring(0, text.length() - 1);
    long amount;
    try {
      amount = Long.parseLong(digits);
    } catch (NumberFormatException malformed) {
      throw new IllegalArgumentException(
          name + " needs a size such as 512m or 8g; got '" + value + "'");
    }
    if (amount < 1 || amount > (Long.MAX_VALUE >>> shift)) {
      throw new IllegalArgumentException(name + " is out of range: " + value);
    }
    return amount << shift;
  }
}
