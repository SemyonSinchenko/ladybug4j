package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.common.memory.RegionFallback;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.CompilationMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.management.ObjectName;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;

/**
 * One worker JVM's measurement of one query in one mode: a JFR recording of compilations only, the
 * cold open, prepare, and first execution, warm-up until the run-to-run spread is stable, and the
 * measured executions. Every execution is drained through the Arrow stream and checked against the
 * cold execution's row count and order-insensitive checksum.
 *
 * <p>Lifetime: one instance per {@link #run}; it owns the database, the connection, and the drain
 * it opens and closes them before {@link #run} returns.
 */
final class BenchmarkWorker {

  /**
   * Generated stage classes, as {@code StageCacheKey.className} names them. They are hidden
   * classes, whose names in compilation events carry a {@code /0x...} suffix (the pattern without
   * it counted no C2 compilation of a generated stage). JDK 25 JFR names them with a {@code .0x...}
   * suffix instead (without that form the counters were still zero).
   */
  static final Pattern STAGE_CLASS =
      Pattern.compile("(^|[.$/])Stage_[0-9a-f]{16}([./]0x[0-9a-f]+)?$");

  private static final Pattern STAGE_NAME = Pattern.compile("Stage_[0-9a-f]{16}");

  private static final String COLD = "cold";
  private static final Instant FORK_START =
      Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime());
  private static final String WARMUP = "warmup";
  private static final String MEASURED = "measured";
  private static final List<String> PHASES = List.of(COLD, WARMUP, MEASURED);

  /**
   * Warm-up ends only after a span at least this long (three seconds) accrued at most {@link
   * #QUIET_COMPILATION_MILLIS} of JIT compilation. The JVM counts a compilation when it completes,
   * so on one CPU several overlapping C2 compilations of half a second each leave whole seconds
   * that look quiet; with a one-second span, a measurement gate ended warm-up there and measured
   * 6-11 s of compilation. From the harness configuration.
   */
  static final long QUIET_SPAN_NANOS =
      HarnessConfig.millis("runner.warmup.quietSpanMillis").toNanos();

  /**
   * 1 % of {@link #QUIET_SPAN_NANOS}: a stray C1 compilation does not keep warm-up running. From
   * the harness configuration.
   */
  static final long QUIET_COMPILATION_MILLIS =
      HarnessConfig.integer("runner.warmup.quietCompilationMillis");

  /** A measured execution slower than this times its fork's median counts as slow. */
  static final double SLOW_MEDIAN_FACTOR =
      HarnessConfig.number("runner.slowExecution.medianFactor");

  /** Changes the row count an execution reports; tests inject a differing execution with it. */
  interface RowCountFilter {
    long rows(int execution, long rows);
  }

  private final WorkerSpec spec;
  private final RowCountFilter rowCountFilter;
  private final Path progress;
  // The JVM's total JIT compilation milliseconds, or -1 when it does not expose them.
  private final LongSupplier compilationMillis;

  private Database database;
  private Connection connection;
  private PreparedStatement statement;
  private ResultDrain drain;
  private int executions;
  private long referenceRows;
  private long referenceUnordered;
  private long referenceOrdered;
  private boolean orderStable = true;
  private String mismatch;
  private final Map<String, PhaseFacts> phases = new LinkedHashMap<>();
  private Map<String, Object> memory;
  private String nativeMemorySummary;
  private final ExecutionSeries series;
  // The phase split of every measured execution: cumulative nanoseconds until execute returned,
  // until the first batch arrived, and until the drain ended; and the engine window, until
  // production ended (capped by the drain), which excludes the client's import of a result that
  // fits the hand-off, as native's window does.
  private long[] splitStarted = new long[16];
  private long[] splitFirstBatch = new long[16];
  private long[] splitDrained = new long[16];
  private long[] splitProduced = new long[16];
  // The System.nanoTime() at which the current execution's production ended, written by the thread
  // that ended it; 0 until then. One marker per worker, so an execution allocates nothing for it.
  private volatile long productionEndedAt;
  private final Runnable productionEndMarker = () -> productionEndedAt = System.nanoTime();
  private int splits;
  private ProcessFacts.Counters measuredStart;
  private ProcessFacts.Counters measuredEnd;
  private ProcessFacts.Counters forkCounters;
  private Long measuredCompilationMillis;
  private Instant measuredEndedAt;
  // Rendered query profiles of chosen executions (see keepProfile), so per-stage and per-key
  // counters of cold, early and steady runs reach the results.
  private final List<Object> profiles = new ArrayList<>();
  // With --series: each run's start, in nanoseconds from the process start, on the clock the
  // compilation events use, so a run's time can be placed against the stage's C2 compilation.
  private final List<Object> seriesStarts = new ArrayList<>();
  // Compilations of generated stage methods (any tier) and region compiles of the whole process.
  private final List<Object> stageMethods = new ArrayList<>();
  private final List<Object> regionCompiles = new ArrayList<>();
  private boolean measuredProfileKept;

  private BenchmarkWorker(
      WorkerSpec spec,
      RowCountFilter rowCountFilter,
      Path progress,
      LongSupplier compilationMillis) {
    this.spec = spec;
    this.rowCountFilter = rowCountFilter;
    this.progress = progress;
    this.compilationMillis = compilationMillis;
    this.series = new ExecutionSeries(spec.fork());
    for (String phase : PHASES) {
      phases.put(phase, new PhaseFacts());
    }
  }

  /** The code generation facts of one phase. */
  private static final class PhaseFacts {
    List<Object> generatedRegions = new ArrayList<>();
    List<Object> fallbackRegions = new ArrayList<>();
    long compileNanos;
    long cacheHits;
    long cacheMisses;
    long cacheTimeouts;
    long c2Compilations;
    // Every top-tier compilation, of engine, runner and JDK code alike.
    long allC2Compilations;
    // Execution memory facts summed over the phase's executions.
    long memoryExecutions;
    long owners;
    long arenasClosed;
    // Morsels the plan's sources handed out, summed over the phase's executions.
    long morsels;
    // Spill facts summed over the phase's executions (QueryProfile totals over all operators).
    long spilledBytes;
    long spilledRuns;
    long spillReadBackBytes;
    // The largest probe-pass count of any one join build, summed over the phase's executions.
    long probePasses;
    boolean region;
    long regionChunks;
    long closedUnreleasedHighWaterBytes;
    long[] regionFallbacks = new long[RegionFallback.values().length];
  }

  /**
   * Measures {@code spec} in this JVM and returns its outcome document. Writes the outcome with the
   * cold timings to {@code progress}, when not null, as soon as the cold phase ended, so a fork
   * stopped later still reports them.
   */
  static Map<String, Object> run(WorkerSpec spec, Path progress) {
    return run(spec, progress, (execution, rows) -> rows);
  }

  static Map<String, Object> run(WorkerSpec spec, Path progress, RowCountFilter rowCountFilter) {
    return run(spec, progress, rowCountFilter, BenchmarkWorker::jvmCompilationMillis);
  }

  /** {@link #run} with {@code compilationMillis} as the JIT compilation clock; for tests. */
  static Map<String, Object> run(
      WorkerSpec spec,
      Path progress,
      RowCountFilter rowCountFilter,
      LongSupplier compilationMillis) {
    return new BenchmarkWorker(spec, rowCountFilter, progress, compilationMillis).measure();
  }

  /** The JVM's total JIT compilation time in milliseconds, or -1 when it does not expose it. */
  static long jvmCompilationMillis() {
    CompilationMXBean compiler = ManagementFactory.getCompilationMXBean();
    return compiler == null || !compiler.isCompilationTimeMonitoringSupported()
        ? -1
        : compiler.getTotalCompilationTime();
  }

  private Map<String, Object> measure() {
    Map<String, Object> outcome = new LinkedHashMap<>();
    outcome.put("status", "ok");
    outcome.put("diagnosticId", null);
    outcome.put("message", null);
    outcome.put("availableProcessors", Runtime.getRuntime().availableProcessors());
    outcome.put("rows", null);
    outcome.put("columnTypes", null);
    outcome.put("checksum", null);
    outcome.put("unorderedChecksum", null);
    outcome.put("orderStable", null);
    outcome.put("cold", null);
    outcome.put("warmup", null);
    outcome.put("measuredNanos", null);
    outcome.put("measuredWindow", null);
    outcome.put("memory", null);
    outcome.put("series", null);
    outcome.put("phaseSplit", null);
    outcome.put("process", null);
    outcome.put("jit", null);
    outcome.put("compilation", null);
    outcome.put("profiles", profiles);
    Instant[] boundaries = new Instant[PHASES.size() + 1];
    Path dump;
    try {
      dump = Files.createTempFile("ladybug4j-bench", ".jfr");
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
    try (Recording recording = new Recording()) {
      recording.setName("ladybug4j-bench");
      recording.enable("jdk.Compilation").withThreshold(Duration.ZERO);
      recording.enable("ladybug4j.RegionCompile");
      recording.enable("ladybug4j.StageMethod");
      recording.enable("jdk.SafepointBegin").withThreshold(Duration.ZERO);
      recording.enable("jdk.SafepointEnd").withThreshold(Duration.ZERO);
      recording.enable("jdk.Deoptimization").withoutStackTrace();
      recording.enable("jdk.CompilationFailure");
      recording.start();
      Recording profile = startProfile();
      try {
        boundaries[0] = Instant.now();
        cold(outcome);
        boundaries[1] = Instant.now();
        writeProgress(outcome);
        // --cold-repeats stops after the cold run; --series times its executions without warm-up.
        if (!spec.coldOnly()) {
          if (spec.series() == 0) {
            warmup(outcome);
          } else {
            series.endWarmup();
          }
          boundaries[2] = Instant.now();
          measured(outcome);
        }
      } catch (RuntimeException | Error failure) {
        fail(outcome, failure);
      } finally {
        // The engine's worker threads end with it, and their switches with them.
        forkCounters = ProcessFacts.read();
        closeEngine(outcome);
        stopProfile(profile);
      }
      Instant end = Instant.now();
      for (int i = 1; i < boundaries.length; i++) {
        if (boundaries[i] == null) {
          boundaries[i] = end;
        }
      }
      boundaries[PHASES.size()] = end;
      recording.stop();
      recording.dump(dump);
      classify(RecordingFile.readAllEvents(dump), boundaries, outcome);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    } finally {
      try {
        Files.deleteIfExists(dump);
      } catch (IOException ignored) {
        // A temporary recording left behind does not change the outcome.
      }
    }
    if (memory != null) {
      memory.put("peakRssBytes", peakRssBytes());
      outcome.put("memory", memory);
    }
    if (spec.series() == 0 ? outcome.get("warmup") != null : outcome.get("measuredNanos") != null) {
      Map<String, Object> seriesJson = series.toJson();
      if (spec.series() > 0) {
        seriesJson.put("startNanosFromForkStart", seriesStarts);
      }
      outcome.put("series", seriesJson);
    }
    if (mismatch != null) {
      outcome.put("status", "mismatch");
      outcome.put("message", mismatch);
      outcome.put("measuredNanos", null);
    }
    if (outcome.get("rows") != null) {
      outcome.put("orderStable", orderStable);
    }
    return outcome;
  }

  /**
   * The options a worker opens its database with; a zero thread count, budget, or per-query limit
   * keeps the engine default. Without {@code executionRegion}, execution governors give each owner
   * its own arena instead of one region per execution. The measurement-only {@code engineOptions}
   * apply last. Shared with {@link LoadWorker}.
   */
  static DatabaseOptions databaseOptions(
      CodegenOptions.Mode mode,
      int threads,
      boolean oneWorkerPerPipeline,
      boolean executionRegion,
      long memoryBudgetBytes,
      long queryMemoryLimitBytes,
      Map<String, String> engineOptions) {
    DatabaseOptions options =
        DatabaseOptions.defaults().withCodegen(CodegenOptions.defaults().withMode(mode));
    if (threads > 0 || oneWorkerPerPipeline) {
      ExecutionOptions execution =
          threads > 0 ? ExecutionOptions.withThreads(threads) : options.execution();
      options = options.withExecution(execution.withSingleWorkerPipelines(oneWorkerPerPipeline));
    }
    if (memoryBudgetBytes > 0) {
      options = options.withMemoryBudgetBytes(memoryBudgetBytes);
    }
    if (queryMemoryLimitBytes > 0) {
      options = options.withQueryMemoryLimitBytes(queryMemoryLimitBytes);
    }
    if (!executionRegion) {
      options = options.withExecution(options.execution().withExecutionRegion(false));
    }
    return EngineOptions.apply(options, engineOptions);
  }

  private void cold(Map<String, Object> outcome) {
    DatabaseOptions options =
        databaseOptions(
            spec.mode(),
            spec.threads(),
            spec.oneWorkerPerPipeline(),
            spec.executionRegion(),
            spec.memoryBudgetBytes(),
            spec.queryMemoryLimitBytes(),
            spec.engineOptions());
    drain = new ResultDrain();
    // The controller subtracts its spawn instant from this: process start to just before open.
    long openEpoch = WorkerLauncher.Ended.epochNanos();
    long start = System.nanoTime();
    database = Database.open(spec.database(), options);
    long opened = System.nanoTime();
    connection = database.connect();
    // The values become the statement's defaults, so every execution runs with them.
    statement = connection.prepare(spec.cypher(), BenchmarkParameters.values(spec.parameters()));
    long prepared = System.nanoTime();
    QueryResult result = connection.execute(statement);
    List<Object> columnTypes = new ArrayList<>();
    for (int c = 0; c < result.columnCount(); c++) {
      columnTypes.add(result.columnType(c).name());
    }
    drain.drain(result, database);
    long executed = System.nanoTime();
    referenceRows = rowCountFilter.rows(executions, drain.rows());
    referenceUnordered = drain.unordered();
    referenceOrdered = drain.ordered();
    executions++;
    recordProfile(result, phases.get(COLD));
    keepProfile(result, COLD);
    Map<String, Object> cold = new LinkedHashMap<>();
    cold.put("openNanos", opened - start);
    cold.put("prepareNanos", prepared - opened);
    cold.put("firstExecutionNanos", executed - prepared);
    cold.put("firstBatchNanos", drain.firstBatchNanoTime() - prepared);
    cold.put("totalNanos", executed - start);
    cold.put("openEpochNanos", openEpoch);
    outcome.put("cold", cold);
    outcome.put("rows", referenceRows);
    outcome.put("columnTypes", columnTypes);
    outcome.put("checksum", ResultChecksum.hex(referenceOrdered));
    outcome.put("unorderedChecksum", ResultChecksum.hex(referenceUnordered));
  }

  private void warmup(Map<String, Object> outcome) {
    long minNanos = spec.warmupMin().toNanos();
    long maxNanos = spec.warmupMax().toNanos();
    int window = spec.window();
    long[] recent = new long[window];
    long[] sorted = new long[window];
    int runs = 0;
    boolean spreadStable = false;
    boolean quiescent = false;
    long start = System.nanoTime();
    long elapsed = 0;
    long compilationAtStart = compilationMillis.getAsLong();
    // The quiet span restarts whenever compilation since its start exceeds the allowance.
    long quietSince = start;
    long compilationAtQuietStart = compilationAtStart;
    while (mismatch == null && elapsed < maxNanos) {
      recent[runs % window] = execute(phases.get(WARMUP), false);
      runs++;
      long now = System.nanoTime();
      elapsed = now - start;
      long compiled = compilationMillis.getAsLong();
      if (compiled < 0) {
        quiescent = true;
      } else if (compiled - compilationAtQuietStart > QUIET_COMPILATION_MILLIS) {
        quietSince = now;
        compilationAtQuietStart = compiled;
        quiescent = false;
      } else {
        quiescent = now - quietSince >= QUIET_SPAN_NANOS;
      }
      if (elapsed >= minNanos && runs >= window) {
        System.arraycopy(recent, 0, sorted, 0, window);
        Arrays.sort(sorted);
        double median =
            (window & 1) == 1
                ? sorted[window / 2]
                : (sorted[window / 2 - 1] + sorted[window / 2]) / 2.0;
        spreadStable = median > 0 && (sorted[window - 1] - sorted[0]) / median <= spec.spread();
        if (spreadStable && quiescent) {
          break;
        }
      }
    }
    long compilationAtEnd = compilationMillis.getAsLong();
    boolean stable = spreadStable && quiescent;
    Map<String, Object> warmup = new LinkedHashMap<>();
    warmup.put("runs", runs);
    warmup.put("nanos", elapsed);
    warmup.put("stable", stable);
    warmup.put(
        "unstableBecause",
        stable
            ? null
            : !spreadStable && !quiescent ? "both" : spreadStable ? "compilation" : "spread");
    warmup.put(
        "compilationMillis", compilationAtStart < 0 ? null : compilationAtEnd - compilationAtStart);
    outcome.put("warmup", warmup);
    series.endWarmup();
  }

  private void measured(Map<String, Object> outcome) {
    long maxNanos = spec.measureMax().toNanos();
    List<Object> times = new ArrayList<>();
    // Sampled before and after the measured window only, never between an execution's start and
    // the release of its result.
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long allocatedBefore = threads.getTotalThreadAllocatedBytes();
    long gcCountBefore = gcCount();
    long gcMillisBefore = gcMillis();
    measuredStart = ProcessFacts.read();
    List<MemoryStatus.ArenaCount> arenasBefore = database.memoryStatus().arenas();
    // Wall clock of the measured window, so a profiler recording of the whole fork can be cut to
    // the measured executions offline.
    long startEpochMillis = System.currentTimeMillis();
    PerfControl perf = PerfControl.fromSystemProperty();
    if (perf != null) {
      perf.enable();
    }
    long compilationBefore = compilationMillis.getAsLong();
    long minNanos = spec.measureMin().toNanos();
    long start = System.nanoTime();
    int seriesLength = spec.series();
    while (mismatch == null) {
      times.add(execute(phases.get(MEASURED), true));
      long elapsed = System.nanoTime() - start;
      if (seriesLength > 0
          ? times.size() >= seriesLength
          : elapsed >= maxNanos || (times.size() >= spec.runs() && elapsed >= minNanos)) {
        break;
      }
    }
    if (perf != null) {
      perf.disable();
      perf.close();
    }
    long allocatedAfter = threads.getTotalThreadAllocatedBytes();
    long compilationAfter = compilationMillis.getAsLong();
    measuredEndedAt = Instant.now();
    measuredCompilationMillis = compilationBefore < 0 ? null : compilationAfter - compilationBefore;
    long endEpochMillis = System.currentTimeMillis();
    measuredEnd = ProcessFacts.read();
    Map<String, Object> window = new LinkedHashMap<>();
    window.put("startEpochMillis", startEpochMillis);
    window.put("endEpochMillis", endEpochMillis);
    long[] slow = slowStreaks(times);
    window.put("slowShare", times.isEmpty() ? null : (double) slow[0] / times.size());
    window.put("longestSlowStreak", times.isEmpty() ? null : slow[1]);
    outcome.put("measuredWindow", window);
    memory = new LinkedHashMap<>();
    memory.put("peakRssBytes", null);
    memory.put(
        "heapAllocatedBytesPerExecution",
        allocatedBefore < 0 || allocatedAfter < 0 || times.isEmpty()
            ? null
            : (allocatedAfter - allocatedBefore) / times.size());
    memory.put("gcCount", gcCount() - gcCountBefore);
    memory.put("gcTimeMillis", gcMillis() - gcMillisBefore);
    long nativeReserved = 0;
    Map<String, Object> pools = new LinkedHashMap<>();
    for (MemoryStatus.PoolStatus pool : database.memoryStatus().pools()) {
      nativeReserved += pool.highWaterBytes();
      pools.put(pool.pool().name(), pool.highWaterBytes());
    }
    memory.put("nativeReservedBytes", nativeReserved);
    memory.put("poolHighWaterBytes", pools);
    PhaseFacts measuredFacts = phases.get(MEASURED);
    long executed = measuredFacts.memoryExecutions;
    memory.put("ownersPerExecution", executed == 0 ? null : measuredFacts.owners / executed);
    memory.put(
        "arenaClosesPerExecution", executed == 0 ? null : measuredFacts.arenasClosed / executed);
    memory.put(
        "morselsPerExecution", executed == 0 ? null : (double) measuredFacts.morsels / executed);
    memory.put(
        "arenaCensusPerExecution",
        times.isEmpty()
            ? null
            : arenaCensus(arenasBefore, database.memoryStatus().arenas(), times.size()));
    if (executed == 0) {
      memory.put("spillPerExecution", null);
    } else {
      Map<String, Object> spill = new LinkedHashMap<>();
      spill.put("spilledBytes", measuredFacts.spilledBytes / executed);
      spill.put("spilledRuns", (double) measuredFacts.spilledRuns / executed);
      spill.put("readBackBytes", measuredFacts.spillReadBackBytes / executed);
      spill.put("probePasses", (double) measuredFacts.probePasses / executed);
      memory.put("spillPerExecution", spill);
    }
    ProcessFacts.Counters measuredCounters = measuredEnd.since(measuredStart);
    memory.put(
        "contextSwitchesPerExecution",
        times.isEmpty()
                || measuredCounters.voluntaryContextSwitches() == null
                || measuredCounters.involuntaryContextSwitches() == null
            ? null
            : (double)
                    (measuredCounters.voluntaryContextSwitches()
                        + measuredCounters.involuntaryContextSwitches())
                / times.size());
    if (measuredFacts.region && executed > 0) {
      Map<String, Object> region = new LinkedHashMap<>();
      region.put("chunksPerExecution", measuredFacts.regionChunks / executed);
      region.put("closedUnreleasedHighWaterBytes", measuredFacts.closedUnreleasedHighWaterBytes);
      Map<String, Object> fallbacks = new LinkedHashMap<>();
      for (RegionFallback reason : RegionFallback.values()) {
        fallbacks.put(
            reason.name().toLowerCase(Locale.ROOT),
            measuredFacts.regionFallbacks[reason.ordinal()] / executed);
      }
      region.put("fallbacksPerExecution", fallbacks);
      memory.put("region", region);
    } else {
      memory.put("region", null);
    }
    if (spec.recording() != null) {
      // While the database is still open, so the summary shows its arenas and mappings.
      nativeMemorySummary = nativeMemorySummary();
    }
    outcome.put("measuredNanos", times);
    Map<String, Object> split = new LinkedHashMap<>();
    split.put("startedNanos", list(splitStarted, splits));
    split.put("firstBatchNanos", list(splitFirstBatch, splits));
    split.put("drainedNanos", list(splitDrained, splits));
    split.put("producedNanos", list(splitProduced, splits));
    outcome.put("phaseSplit", split);
  }

  private static List<Object> list(long[] values, int count) {
    List<Object> list = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      list.add(values[i]);
    }
    return list;
  }

  /** Adds one measured execution's phase split, growing the arrays geometrically. */
  private void addSplit(long started, long firstBatch, long drained, long produced) {
    if (splits == splitStarted.length) {
      splitStarted = Arrays.copyOf(splitStarted, splits * 2);
      splitFirstBatch = Arrays.copyOf(splitFirstBatch, splits * 2);
      splitDrained = Arrays.copyOf(splitDrained, splits * 2);
      splitProduced = Arrays.copyOf(splitProduced, splits * 2);
    }
    splitStarted[splits] = started;
    splitFirstBatch[splits] = firstBatch;
    splitDrained[splits] = drained;
    splitProduced[splits] = produced;
    splits++;
  }

  private static long gcCount() {
    long count = 0;
    for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
      count += Math.max(0, collector.getCollectionCount());
    }
    return count;
  }

  private static long gcMillis() {
    long millis = 0;
    for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
      millis += Math.max(0, collector.getCollectionTime());
    }
    return millis;
  }

  /** {@code VmHWM} of {@code /proc/self/status}; null where the system has no such file. */
  static Long peakRssBytes() {
    try {
      for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
        if (line.startsWith("VmHWM:")) {
          String[] parts = line.substring(6).trim().split("\\s+");
          return Long.parseLong(parts[0]) * 1024;
        }
      }
    } catch (IOException | RuntimeException absent) {
      return null;
    }
    return null;
  }

  /**
   * Starts this fork's flight recording when the spec names one: the JDK {@code profile} settings
   * plus every ladybug4j event at threshold zero, the overlay {@code benchmark/perf/ladybug4j.jfc}
   * applies.
   */
  private Recording startProfile() throws IOException {
    if (spec.recording() == null) {
      return null;
    }
    Map<String, String> settings;
    try {
      settings = new LinkedHashMap<>(Configuration.getConfiguration("profile").getSettings());
    } catch (java.text.ParseException failure) {
      throw new IOException("the JDK profile settings cannot be read", failure);
    }
    for (String event :
        List.of(
            "PreparePhase",
            "Query",
            "RegionCompile",
            "PipelineTask",
            "TaskWorker",
            "Morsel",
            "OperatorMorsel")) {
      settings.put("ladybug4j." + event + "#enabled", "true");
      settings.put("ladybug4j." + event + "#threshold", "0 ms");
      settings.put("ladybug4j." + event + "#stackTrace", "false");
    }
    Recording profile = new Recording(settings);
    profile.setName("ladybug4j-fork-profile");
    profile.setToDisk(true);
    profile.setDestination(spec.recording());
    profile.start();
    return profile;
  }

  /**
   * Stops and writes this fork's recording, and next to it the native memory tracking summary when
   * the fork runs with {@code -XX:NativeMemoryTracking}.
   */
  private void stopProfile(Recording profile) {
    if (profile == null) {
      return;
    }
    profile.stop();
    profile.close();
    if (nativeMemorySummary != null) {
      try {
        Files.writeString(Path.of(spec.recording() + ".nmt.txt"), nativeMemorySummary);
      } catch (IOException ignored) {
        // The summary is optional; the recording itself is already written.
      }
    }
  }

  /** The {@code VM.native_memory summary} text; null when native memory tracking is off. */
  private static String nativeMemorySummary() {
    try {
      Object summary =
          ManagementFactory.getPlatformMBeanServer()
              .invoke(
                  new ObjectName("com.sun.management:type=DiagnosticCommand"),
                  "vmNativeMemory",
                  new Object[] {new String[] {"summary"}},
                  new String[] {String[].class.getName()});
      String text = String.valueOf(summary);
      return text.contains("not enabled") ? null : text;
    } catch (javax.management.JMException | RuntimeException unavailable) {
      return null;
    }
  }

  /**
   * One timed execution, from execute until the drained stream is released; a {@code measured} one
   * also records its phase split.
   */
  private long execute(PhaseFacts phase, boolean measured) {
    productionEndedAt = 0;
    if (spec.series() > 0) {
      seriesStarts.add(Duration.between(FORK_START, Instant.now()).toNanos());
    }
    long start = System.nanoTime();
    QueryResult result = connection.execute(statement);
    long started = System.nanoTime();
    result.whenProductionEnded(productionEndMarker);
    drain.drain(result, database);
    long end = System.nanoTime();
    long nanos = end - start;
    series.add(nanos);
    if (measured) {
      long produced = productionEndedAt;
      addSplit(
          started - start,
          drain.firstBatchNanoTime() - start,
          nanos,
          produced == 0 ? nanos : Math.min(produced - start, nanos));
    }
    long rows = rowCountFilter.rows(executions, drain.rows());
    if (rows != referenceRows || drain.unordered() != referenceUnordered) {
      mismatch =
          "execution "
              + executions
              + " returned "
              + rows
              + " rows with order-insensitive checksum "
              + ResultChecksum.hex(drain.unordered())
              + "; the cold execution returned "
              + referenceRows
              + " rows with "
              + ResultChecksum.hex(referenceUnordered);
    }
    if (drain.ordered() != referenceOrdered) {
      orderStable = false;
    }
    executions++;
    recordProfile(result, phase);
    if (measured) {
      keepMeasuredProfile(result);
    }
    return nanos;
  }

  /**
   * Keeps the profile of a measured execution: in a series (cold fork) runs 1, 5 and 20 and the
   * last, counted after the cold run; otherwise the first measured execution only.
   */
  private void keepMeasuredProfile(QueryResult result) {
    if (spec.series() > 0) {
      long run = executions - 1;
      if (run == 1 || run == 5 || run == 20 || run == spec.series()) {
        keepProfile(result, "run-" + run);
      }
    } else if (!measuredProfileKept) {
      measuredProfileKept = true;
      keepProfile(result, MEASURED);
    }
  }

  private void keepProfile(QueryResult result, String run) {
    Map<String, Object> entry = new LinkedHashMap<>();
    entry.put("run", run);
    entry.put("profile", result.profile().render(result.plan()));
    profiles.add(entry);
  }

  /**
   * The database-wide shared arenas opened and closed per measured execution, from the census
   * difference between {@code before} and {@code after}: one entry per pool, holder kind, reason
   * and purpose that changed, so every lifetime (execution, results, retained chunks, page cache,
   * derived structures) is counted, not only the execution governor's.
   */
  static List<Object> arenaCensus(
      List<MemoryStatus.ArenaCount> before, List<MemoryStatus.ArenaCount> after, int executions) {
    Map<String, long[]> earlier = new LinkedHashMap<>();
    for (MemoryStatus.ArenaCount count : before) {
      earlier.put(censusKey(count), new long[] {count.opened(), count.closed()});
    }
    List<Object> entries = new ArrayList<>();
    for (MemoryStatus.ArenaCount count : after) {
      long[] base = earlier.getOrDefault(censusKey(count), new long[2]);
      long opened = count.opened() - base[0];
      long closed = count.closed() - base[1];
      if (opened == 0 && closed == 0) {
        continue;
      }
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("pool", count.pool().name());
      entry.put("holderKind", count.holderKind());
      entry.put("reason", count.reason().name());
      entry.put("purpose", count.purpose() == null ? null : count.purpose().name());
      entry.put("opened", (double) opened / executions);
      entry.put("closed", (double) closed / executions);
      entries.add(entry);
    }
    return entries;
  }

  private static String censusKey(MemoryStatus.ArenaCount count) {
    return count.pool() + "/" + count.holderKind() + "/" + count.reason() + "/" + count.purpose();
  }

  /** Adds the execution's compile time and keeps its regions as the phase's last ones. */
  private void recordProfile(QueryResult result, PhaseFacts phase) {
    if (!result.awaitProductionEnded(Duration.ofSeconds(30).toNanos())) {
      throw new IllegalStateException("production did not end after the result was drained");
    }
    // The profile indexes the operators of the plan the execution ran, which after adaptive
    // re-planning is not the statement's plan.
    QueryProfile profile = result.profile();
    QueryProfile.ExecutionMemory memory = profile.executionMemory();
    if (memory != null) {
      phase.memoryExecutions++;
      phase.owners += memory.ownersAllocated();
      phase.arenasClosed += memory.arenasClosed();
      phase.morsels += profile.total(QueryProfile.Metric.MORSELS);
      phase.spilledBytes += profile.total(QueryProfile.Metric.SPILLED_BYTES);
      phase.spilledRuns += profile.total(QueryProfile.Metric.SPILLED_RUNS);
      phase.spillReadBackBytes += profile.total(QueryProfile.Metric.SPILL_READ_BACK_BYTES);
      long passes = 0;
      for (int operator = 0; operator < result.plan().operatorCount(); operator++) {
        passes = Math.max(passes, profile.get(QueryProfile.Metric.SPILL_PROBE_PASSES, operator));
      }
      phase.probePasses += passes;
      if (memory.region() != null) {
        phase.region = true;
        phase.regionChunks += memory.region().chunks();
        phase.closedUnreleasedHighWaterBytes =
            Math.max(
                phase.closedUnreleasedHighWaterBytes,
                memory.region().closedUnreleasedHighWaterBytes());
        for (RegionFallback reason : RegionFallback.values()) {
          phase.regionFallbacks[reason.ordinal()] += memory.region().fallbacks(reason);
        }
      }
    }
    phase.generatedRegions = new ArrayList<>();
    phase.fallbackRegions = new ArrayList<>();
    for (int operator = 0; operator < result.plan().operatorCount(); operator++) {
      String status = profile.codegenStatus(operator);
      if (status == null || status.equals("NOT_COMPILED")) {
        continue;
      }
      if (status.equals("GENERATED")) {
        phase.generatedRegions.add(operator);
      } else {
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("firstOperatorId", operator);
        fallback.put("reason", status);
        phase.fallbackRegions.add(fallback);
      }
      phase.compileNanos += profile.codegenCompileNanos(operator);
    }
  }

  private void fail(Map<String, Object> outcome, Throwable failure) {
    UnsupportedFeatureException unsupported = unsupported(failure);
    if (unsupported != null) {
      outcome.put("status", "unsupported");
      outcome.put("diagnosticId", unsupported.diagnosticId());
      outcome.put("message", unsupported.getMessage());
    } else {
      outcome.put("status", "failed");
      outcome.put(
          "message", failure.getMessage() == null ? failure.toString() : failure.getMessage());
    }
    outcome.put("measuredNanos", null);
    if (failure instanceof VirtualMachineError error) {
      throw error;
    }
  }

  /** The unsupported-feature cause of {@code failure}, or null. */
  static UnsupportedFeatureException unsupported(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof UnsupportedFeatureException unsupported) {
        return unsupported;
      }
    }
    return null;
  }

  private void closeEngine(Map<String, Object> outcome) {
    try {
      if (connection != null) {
        connection.close();
      }
      if (database != null) {
        database.close();
      }
      if (drain != null) {
        drain.close();
      }
    } catch (RuntimeException failure) {
      if ("ok".equals(outcome.get("status"))) {
        fail(outcome, failure);
      }
    }
  }

  private void writeProgress(Map<String, Object> outcome) {
    if (progress == null) {
      return;
    }
    Map<String, Object> partial = new LinkedHashMap<>(outcome);
    partial.put("status", "running");
    try {
      JsonWriter.writeAtomically(progress, partial);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  /**
   * The fork's scheduling facts: the {@code procfs} counters of the whole process, read before the
   * engine closed, its safepoints and peak thread count, and under {@code measured} the same
   * counters over the measured executions only, when they ran.
   */
  private Map<String, Object> processFacts(
      long safepoints, long safepointNanos, long measuredSafepoints, long measuredSafepointNanos) {
    Map<String, Object> facts = new LinkedHashMap<>();
    (forkCounters != null ? forkCounters : ProcessFacts.read()).putInto(facts);
    facts.put("peakThreads", ManagementFactory.getThreadMXBean().getPeakThreadCount());
    facts.put("safepoints", safepoints);
    facts.put("safepointNanos", safepointNanos);
    if (measuredStart != null && measuredEnd != null) {
      Map<String, Object> measured = new LinkedHashMap<>();
      measuredEnd.since(measuredStart).putInto(measured);
      measured.put("safepoints", measuredSafepoints);
      measured.put("safepointNanos", measuredSafepointNanos);
      facts.put("measured", measured);
    } else {
      facts.put("measured", null);
    }
    return facts;
  }

  /** {@code type::name} of a recorded method, for the JIT facts. */
  private static String methodName(RecordedMethod method) {
    return method.getType().getName() + "::" + method.getName();
  }

  /**
   * The count of {@code times} slower than 1.5 times their median, and the longest run of such
   * times in a row: a fork whose executions alternate between two speeds in streaks shows it here
   * even when its median lands on one of them.
   */
  static long[] slowStreaks(List<Object> times) {
    if (times.isEmpty()) {
      return new long[2];
    }
    long[] sorted = new long[times.size()];
    for (int i = 0; i < sorted.length; i++) {
      sorted[i] = ((Number) times.get(i)).longValue();
    }
    Arrays.sort(sorted);
    int n = sorted.length;
    double median = (n & 1) == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0;
    long slow = 0;
    long streak = 0;
    long longest = 0;
    for (Object time : times) {
      if (((Number) time).longValue() > SLOW_MEDIAN_FACTOR * median) {
        slow++;
        streak++;
        longest = Math.max(longest, streak);
      } else {
        streak = 0;
      }
    }
    return new long[] {slow, longest};
  }

  /** Splits the recorded compilation events into the phases {@code boundaries} delimit. */
  private void classify(List<RecordedEvent> events, Instant[] boundaries, Map<String, Object> out) {
    Instant forkStart = FORK_START;
    Instant firstC2 = null;
    Map<Long, Instant> safepointStarts = new LinkedHashMap<>();
    long safepoints = 0;
    long safepointNanos = 0;
    long measuredSafepoints = 0;
    long measuredSafepointNanos = 0;
    JitFacts jit = new JitFacts();
    Map<String, Integer> bytecodeBytes = new LinkedHashMap<>();
    for (RecordedEvent event : events) {
      if (event.getEventType().getName().equals("ladybug4j.StageMethod")) {
        bytecodeBytes.put(
            stageMethodKey(event.getString("stageClass"), event.getString("method")),
            event.getInt("bytecodeBytes"));
      }
    }
    for (RecordedEvent event : events) {
      switch (event.getEventType().getName()) {
        case "jdk.Compilation" -> {
          RecordedMethod method = event.getValue("method");
          if (method != null) {
            jit.addCompilation(
                event.getLong("compileId"),
                methodName(method),
                ((Number) event.getValue("compileLevel")).intValue());
            if (STAGE_CLASS.matcher(method.getType().getName()).find()) {
              Map<String, Object> entry = stageMethod(event, method, forkStart);
              entry.put(
                  "bytecodeBytes",
                  bytecodeBytes.get(stageMethodKey(method.getType().getName(), method.getName())));
              stageMethods.add(entry);
            }
          }
        }
        case "ladybug4j.RegionCompile" -> regionCompiles.add(regionCompile(event, forkStart));
        case "jdk.Deoptimization" -> {
          RecordedMethod method = event.getValue("method");
          jit.addDeoptimization(
              method == null ? null : methodName(method), event.getString("reason"));
        }
        case "jdk.CompilationFailure" ->
            jit.addFailure(event.getLong("compileId"), event.getString("failureMessage"));
        case "jdk.SafepointBegin" ->
            safepointStarts.put(event.getLong("safepointId"), event.getStartTime());
        case "jdk.SafepointEnd" -> {
          Instant begun = safepointStarts.remove(event.getLong("safepointId"));
          if (begun != null) {
            long nanos = Duration.between(begun, event.getEndTime()).toNanos();
            safepoints++;
            safepointNanos += nanos;
            if (!begun.isBefore(boundaries[2]) && begun.isBefore(boundaries[3])) {
              measuredSafepoints++;
              measuredSafepointNanos += nanos;
            }
          }
        }
        default -> {}
      }
    }
    out.put(
        "process",
        processFacts(safepoints, safepointNanos, measuredSafepoints, measuredSafepointNanos));
    out.put("jit", jit.toJson());
    for (RecordedEvent event : events) {
      Instant at = event.getStartTime();
      int phaseIndex = -1;
      for (int i = 0; i < PHASES.size(); i++) {
        if (!at.isBefore(boundaries[i]) && at.isBefore(boundaries[i + 1])) {
          phaseIndex = i;
        }
      }
      if (phaseIndex < 0 && !at.isBefore(boundaries[PHASES.size()])) {
        phaseIndex = PHASES.size() - 1;
      }
      if (phaseIndex < 0) {
        continue;
      }
      PhaseFacts phase = phases.get(PHASES.get(phaseIndex));
      switch (event.getEventType().getName()) {
        case "ladybug4j.RegionCompile" -> {
          switch (event.getString("cacheStatus")) {
            case "HIT" -> phase.cacheHits++;
            case "MISS" -> phase.cacheMisses++;
            case "TIMEOUT" -> phase.cacheTimeouts++;
            default -> {}
          }
        }
        case "jdk.Compilation" -> {
          RecordedMethod method = event.getValue("method");
          int level = ((Number) event.getValue("compileLevel")).intValue();
          if (level == 4 && measuredEndedAt != null && at.isBefore(measuredEndedAt)) {
            phase.allC2Compilations++;
          }
          if (method != null
              && level == 4
              && STAGE_CLASS.matcher(method.getType().getName()).find()) {
            phase.c2Compilations++;
            if (firstC2 == null || at.isBefore(firstC2)) {
              firstC2 = at;
            }
          }
        }
        default -> {}
      }
    }
    Map<String, Object> codegen = new LinkedHashMap<>();
    Map<String, Object> c2 = new LinkedHashMap<>();
    for (String name : PHASES) {
      PhaseFacts phase = phases.get(name);
      Map<String, Object> facts = new LinkedHashMap<>();
      facts.put("generatedRegions", phase.generatedRegions);
      facts.put("fallbackRegions", phase.fallbackRegions);
      facts.put("compileNanos", phase.compileNanos);
      facts.put("cacheHits", phase.cacheHits);
      facts.put("cacheMisses", phase.cacheMisses);
      facts.put("cacheTimeouts", phase.cacheTimeouts);
      codegen.put(name, facts);
      c2.put(name, phase.c2Compilations);
    }
    c2.put(
        "firstNanosFromForkStart",
        firstC2 == null ? null : Duration.between(forkStart, firstC2).toNanos());
    c2.put("stageMethods", stageMethods);
    c2.put("regionCompiles", regionCompiles);
    out.put("codegen", codegen);
    out.put("c2", c2);
    if (out.get("measuredWindow") != null) {
      Map<String, Object> compilation = new LinkedHashMap<>();
      compilation.put("measuredMillis", measuredCompilationMillis);
      compilation.put("measuredC2Compilations", phases.get(MEASURED).allC2Compilations);
      out.put("compilation", compilation);
    }
  }

  /**
   * The key of a generated stage method: the stage's {@code Stage_<hash>} name (without package or
   * hidden-class suffix) and the method name; null for another class.
   */
  private static String stageMethodKey(String className, String method) {
    Matcher matcher = STAGE_NAME.matcher(className == null ? "" : className);
    return matcher.find() ? matcher.group() + "::" + method : null;
  }

  /** One compilation of a generated stage method: tier, sizes, compile time and when it ended. */
  private static Map<String, Object> stageMethod(
      RecordedEvent event, RecordedMethod method, Instant forkStart) {
    Map<String, Object> entry = new LinkedHashMap<>();
    entry.put("method", methodName(method));
    entry.put("level", ((Number) event.getValue("compileLevel")).intValue());
    entry.put("osr", event.getBoolean("isOsr"));
    entry.put("succeeded", event.getBoolean("succeded"));
    entry.put("codeSize", event.getLong("codeSize"));
    entry.put("inlinedBytes", event.getLong("inlinedBytes"));
    entry.put("durationNanos", event.getDuration().toNanos());
    entry.put("endNanosFromForkStart", Duration.between(forkStart, event.getEndTime()).toNanos());
    return entry;
  }

  /** One region compile request: its class size, render and compile time, and when it ended. */
  private static Map<String, Object> regionCompile(RecordedEvent event, Instant forkStart) {
    Map<String, Object> entry = new LinkedHashMap<>();
    entry.put("pipelineId", event.getInt("pipelineId"));
    entry.put("firstOperatorId", event.getInt("firstOperatorId"));
    entry.put("cacheStatus", event.getString("cacheStatus"));
    entry.put("generated", event.getBoolean("generated"));
    entry.put("classBytes", event.getInt("classBytes"));
    entry.put("renderNanos", event.getLong("renderNanos"));
    entry.put("compileNanos", event.getLong("compileNanos"));
    entry.put("queueWaitNanos", event.getLong("queueWaitNanos"));
    entry.put("endNanosFromForkStart", Duration.between(forkStart, event.getEndTime()).toNanos());
    return entry;
  }
}
