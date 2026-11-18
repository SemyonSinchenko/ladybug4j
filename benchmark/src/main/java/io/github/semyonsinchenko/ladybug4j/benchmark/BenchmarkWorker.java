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
import java.util.regex.Pattern;
import javax.management.ObjectName;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;

/**
 * One worker JVM's measurement of one query in one mode (design D4 of change 102): a JFR recording
 * of compilations only, the cold open, prepare, and first execution, warm-up until the run-to-run
 * spread is stable, and the measured executions. Every execution is drained through the Arrow
 * stream and checked against the cold execution's row count and order-insensitive checksum.
 *
 * <p>Lifetime: one instance per {@link #run}; it owns the database, the connection, and the drain
 * it opens and closes them before {@link #run} returns.
 */
final class BenchmarkWorker {

  /** Generated stage classes, as {@code StageCacheKey.className} names them. */
  private static final Pattern STAGE_CLASS = Pattern.compile("(^|[.$])Stage_[0-9a-f]{16}$");

  private static final String COLD = "cold";
  private static final String WARMUP = "warmup";
  private static final String MEASURED = "measured";
  private static final List<String> PHASES = List.of(COLD, WARMUP, MEASURED);

  /** Changes the row count an execution reports; tests inject a differing execution with it. */
  interface RowCountFilter {
    long rows(int execution, long rows);
  }

  private final WorkerSpec spec;
  private final RowCountFilter rowCountFilter;
  private final Path progress;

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
  // The phase split of every measured execution (change 124.10, design D4): cumulative nanoseconds
  // until execute returned, until the first batch arrived, and until the drain ended.
  private long[] splitStarted = new long[16];
  private long[] splitFirstBatch = new long[16];
  private long[] splitDrained = new long[16];
  private int splits;
  private ProcessFacts.Counters measuredStart;
  private ProcessFacts.Counters measuredEnd;
  private ProcessFacts.Counters forkCounters;

  private BenchmarkWorker(WorkerSpec spec, RowCountFilter rowCountFilter, Path progress) {
    this.spec = spec;
    this.rowCountFilter = rowCountFilter;
    this.progress = progress;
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
    // Execution memory facts summed over the phase's executions (change 124.8).
    long memoryExecutions;
    long owners;
    long arenasClosed;
    // Morsels the plan's sources handed out, summed over the phase's executions (change 135.5).
    long morsels;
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
    return new BenchmarkWorker(spec, rowCountFilter, progress).measure();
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
        warmup(outcome);
        boundaries[2] = Instant.now();
        measured(outcome);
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
    if (outcome.get("warmup") != null) {
      outcome.put("series", series.toJson());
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
    Map<String, Object> cold = new LinkedHashMap<>();
    cold.put("openNanos", opened - start);
    cold.put("prepareNanos", prepared - opened);
    cold.put("firstExecutionNanos", executed - prepared);
    cold.put("totalNanos", executed - start);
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
    boolean stable = false;
    long start = System.nanoTime();
    long elapsed = 0;
    while (mismatch == null && elapsed < maxNanos) {
      recent[runs % window] = execute(phases.get(WARMUP), false);
      runs++;
      elapsed = System.nanoTime() - start;
      if (elapsed >= minNanos && runs >= window) {
        System.arraycopy(recent, 0, sorted, 0, window);
        Arrays.sort(sorted);
        double median =
            (window & 1) == 1
                ? sorted[window / 2]
                : (sorted[window / 2 - 1] + sorted[window / 2]) / 2.0;
        if (median > 0 && (sorted[window - 1] - sorted[0]) / median <= spec.spread()) {
          stable = true;
          break;
        }
      }
    }
    Map<String, Object> warmup = new LinkedHashMap<>();
    warmup.put("runs", runs);
    warmup.put("nanos", elapsed);
    warmup.put("stable", stable);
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
    // Wall clock of the measured window, so a profiler recording of the whole fork can be cut to
    // the measured executions offline.
    long startEpochMillis = System.currentTimeMillis();
    PerfControl perf = PerfControl.fromSystemProperty();
    if (perf != null) {
      perf.enable();
    }
    long start = System.nanoTime();
    while (mismatch == null && times.size() < spec.runs()) {
      times.add(execute(phases.get(MEASURED), true));
      if (System.nanoTime() - start >= maxNanos) {
        break;
      }
    }
    if (perf != null) {
      perf.disable();
      perf.close();
    }
    long allocatedAfter = threads.getTotalThreadAllocatedBytes();
    long endEpochMillis = System.currentTimeMillis();
    measuredEnd = ProcessFacts.read();
    Map<String, Object> window = new LinkedHashMap<>();
    window.put("startEpochMillis", startEpochMillis);
    window.put("endEpochMillis", endEpochMillis);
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
  private void addSplit(long started, long firstBatch, long drained) {
    if (splits == splitStarted.length) {
      splitStarted = Arrays.copyOf(splitStarted, splits * 2);
      splitFirstBatch = Arrays.copyOf(splitFirstBatch, splits * 2);
      splitDrained = Arrays.copyOf(splitDrained, splits * 2);
    }
    splitStarted[splits] = started;
    splitFirstBatch[splits] = firstBatch;
    splitDrained[splits] = drained;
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
    long start = System.nanoTime();
    QueryResult result = connection.execute(statement);
    long started = System.nanoTime();
    drain.drain(result, database);
    long end = System.nanoTime();
    long nanos = end - start;
    series.add(nanos);
    if (measured) {
      addSplit(started - start, drain.firstBatchNanoTime() - start, nanos);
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
    return nanos;
  }

  /** Adds the execution's compile time and keeps its regions as the phase's last ones. */
  private void recordProfile(QueryResult result, PhaseFacts phase) {
    if (!result.awaitProductionEnded(Duration.ofSeconds(30).toNanos())) {
      throw new IllegalStateException("production did not end after the result was drained");
    }
    QueryProfile profile = result.profile();
    QueryProfile.ExecutionMemory memory = profile.executionMemory();
    if (memory != null) {
      phase.memoryExecutions++;
      phase.owners += memory.ownersAllocated();
      phase.arenasClosed += memory.arenasClosed();
      phase.morsels += profile.total(QueryProfile.Metric.MORSELS);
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
    for (int operator = 0; operator < statement.plan().operatorCount(); operator++) {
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
   * The fork's scheduling facts (change 124.10, design D4): the {@code procfs} counters of the
   * whole process, read before the engine closed, its safepoints and peak thread count, and under
   * {@code measured} the same counters over the measured executions only, when they ran.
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

  /** Splits the recorded compilation events into the phases {@code boundaries} delimit. */
  private void classify(List<RecordedEvent> events, Instant[] boundaries, Map<String, Object> out) {
    Instant forkStart = Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime());
    Instant firstC2 = null;
    Map<Long, Instant> safepointStarts = new LinkedHashMap<>();
    long safepoints = 0;
    long safepointNanos = 0;
    long measuredSafepoints = 0;
    long measuredSafepointNanos = 0;
    JitFacts jit = new JitFacts();
    for (RecordedEvent event : events) {
      switch (event.getEventType().getName()) {
        case "jdk.Compilation" -> {
          RecordedMethod method = event.getValue("method");
          if (method != null) {
            jit.addCompilation(
                event.getLong("compileId"),
                methodName(method),
                ((Number) event.getValue("compileLevel")).intValue());
          }
        }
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
    out.put("codegen", codegen);
    out.put("c2", c2);
  }
}
