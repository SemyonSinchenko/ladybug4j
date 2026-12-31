package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.memory.ExecutionRegion;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.TemporalAdjacencyOptions;
import io.github.semyonsinchenko.ladybug4j.main.WorkDirectory;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The measurement-only engine options of {@code --engine-option <name>=<value>}: an allowlist of
 * existing internal settings, none of them a user setting. Every value is validated by applying it
 * to the default options, so the engine's own constraints decide (the region chunk size, for
 * example, stays within 64 KiB to 1 MiB). Nothing outside the allowlist can be set.
 */
final class EngineOptions {

  /** The allowlist, in the order the help lists it. */
  static final List<String> NAMES =
      List.of(
          "region.chunkBytes",
          "join.chunkShift",
          "join.hashPartitionBits",
          "join.directDensity",
          "join.directEnabled",
          "join.vectorIdHash",
          "aggregate.directorySlots",
          "codegen.tieredThreshold",
          "codegen.adaptiveTimeBudgetMillis",
          "codegen.warmUp",
          "codegen.stageSeed",
          "codegen.vectorFlavors",
          "scheduler.rowsPerWorker",
          "scheduler.splitEveryNodeTable",
          "execution.vectorCapacity",
          "database.exclusiveReads",
          "work.directory",
          "work.stageProfiles",
          "adjacency.temporal",
          "graph.timeRespecting.sourceBatch",
          "graph.timeRespecting.resultForms",
          "graph.timeRespecting.dominance",
          "graph.parallelWalkSources",
          "optimizer.rules",
          "optimizer.disabledRules");

  private EngineOptions() {}

  /**
   * Parses {@code name=value} arguments into a map in argument order and validates each value.
   *
   * @throws IllegalArgumentException naming the allowed options for an unknown name, or the value
   *     and the engine's reason for an invalid one
   */
  static Map<String, String> parse(List<String> arguments) {
    Map<String, String> options = new LinkedHashMap<>();
    for (String argument : arguments) {
      int equals = argument.indexOf('=');
      if (equals < 0) {
        throw new IllegalArgumentException(
            "--engine-option needs <name>=<value>, got '" + argument + "'");
      }
      String name = argument.substring(0, equals).strip();
      String value = argument.substring(equals + 1).strip();
      if (!NAMES.contains(name)) {
        throw new IllegalArgumentException(
            "unknown --engine-option "
                + name
                + "; the allowed options are "
                + String.join(", ", NAMES));
      }
      if (options.put(name, value) != null) {
        throw new IllegalArgumentException("--engine-option " + name + " is given twice");
      }
      try {
        apply(DatabaseOptions.defaults(), Map.of(name, value));
      } catch (IllegalArgumentException invalid) {
        throw new IllegalArgumentException(
            "--engine-option " + name + "=" + value + " is invalid: " + invalid.getMessage());
      }
    }
    // Stage profiles live in the work directory.
    if (booleanValue(options.getOrDefault("work.stageProfiles", "false"))
        && !options.containsKey("work.directory")) {
      throw new IllegalArgumentException("--engine-option work.stageProfiles needs work.directory");
    }
    return options;
  }

  /**
   * {@code options} with every entry of {@code set} applied; apply last, after the thread count,
   * budget, and per-query limit, because the region keeps its default size threshold and cap of the
   * effective per-query limit.
   */
  static DatabaseOptions apply(DatabaseOptions options, Map<String, String> set) {
    ExecutionOptions execution = options.execution();
    CodegenOptions codegen = options.codegen();
    ExecutionOptions.TimeRespectingSettings timeRespecting = execution.timeRespecting();
    for (Map.Entry<String, String> entry : set.entrySet()) {
      String value = entry.getValue();
      switch (entry.getKey()) {
        case "region.chunkBytes" -> {
          long limit = Math.min(options.queryMemoryLimitBytes(), options.memoryBudgetBytes());
          ExecutionRegion.Settings defaults = ExecutionRegion.Settings.defaults(limit);
          execution =
              execution.withRegionSettings(
                  new ExecutionRegion.Settings(
                      longValue(value),
                      defaults.sizeThresholdBytes(),
                      defaults.capBytes(),
                      defaults.unitCapBytes()));
        }
        case "join.chunkShift" -> execution = execution.withJoinChunkShift(intValue(value));
        case "join.hashPartitionBits" ->
            execution = execution.withHashPartitionBits(intValue(value));
        case "join.directDensity" -> execution = withDirectJoinDensity(execution, intValue(value));
        case "join.directEnabled" -> execution = execution.withDirectJoin(booleanValue(value));
        case "join.vectorIdHash" -> execution = withVectorIdHash(execution, booleanValue(value));
        case "aggregate.directorySlots" ->
            execution = execution.withAggregateDirectorySlots(intValue(value));
        case "codegen.tieredThreshold" -> codegen = withTieredThreshold(codegen, intValue(value));
        case "codegen.vectorFlavors" ->
            codegen =
                booleanValue(value)
                    ? codegen
                    : codegen.withFault(
                        io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions.Fault
                            .SCALAR_FLAVORS);
        case "codegen.adaptiveTimeBudgetMillis" ->
            codegen = codegen.withAdaptiveTimeBudget(java.time.Duration.ofMillis(longValue(value)));
        case "codegen.stageSeed" -> codegen = codegen.withStageSeed(booleanValue(value));
        case "codegen.warmUp" -> codegen = codegen.withWarmUp(warmUp(value));
        case "scheduler.rowsPerWorker" -> execution = execution.withRowsPerWorker(intValue(value));
        case "scheduler.splitEveryNodeTable" ->
            execution = execution.withSplitEveryNodeTable(booleanValue(value));
        case "execution.vectorCapacity" ->
            execution = execution.withVectorCapacity(intValue(value));
        // Applied after the loop: database options, not execution options.
        case "database.exclusiveReads" -> booleanValue(value);
        case "work.directory" -> workDirectory(value);
        case "work.stageProfiles" -> booleanValue(value);
        case "adjacency.temporal" -> temporalAdjacency(value);
        // Collected first and checked together after the loop, so their order does not matter.
        case "graph.timeRespecting.sourceBatch" ->
            timeRespecting =
                new ExecutionOptions.TimeRespectingSettings(
                    intValue(value), timeRespecting.resultForms(), timeRespecting.dominance());
        case "graph.timeRespecting.resultForms" ->
            timeRespecting =
                new ExecutionOptions.TimeRespectingSettings(
                    timeRespecting.sourceBatch(), booleanValue(value), false);
        case "graph.timeRespecting.dominance" -> booleanValue(value);
        case "graph.parallelWalkSources" ->
            execution = execution.withParallelWalkSources(booleanValue(value));
        // Applied after the loop: database options, not execution options.
        case "optimizer.rules", "optimizer.disabledRules" ->
            optimizerRules(
                    set.getOrDefault("optimizer.rules", ""),
                    set.getOrDefault("optimizer.disabledRules", ""))
                .sequence();
        default -> throw new IllegalArgumentException("unknown engine option " + entry.getKey());
      }
    }
    timeRespecting = withSwitches(timeRespecting, set);
    String adjacency = set.get("adjacency.temporal");
    return options
        .withExecution(execution.withTimeRespecting(timeRespecting))
        .withCodegen(codegen)
        .withExclusiveReads(exclusiveReads(set))
        .withWork(
            set.containsKey("work.directory")
                ? new WorkDirectory(
                    workDirectory(set.get("work.directory")),
                    0,
                    booleanValue(set.getOrDefault("work.stageProfiles", "false")))
                : options.work())
        .withOptimizerRules(
            set.containsKey("optimizer.rules") || set.containsKey("optimizer.disabledRules")
                ? optimizerRules(
                    set.getOrDefault("optimizer.rules", ""),
                    set.getOrDefault("optimizer.disabledRules", ""))
                : options.optimizerRules())
        .withTemporalAdjacency(
            adjacency == null ? options.temporalAdjacency() : temporalAdjacency(adjacency));
  }

  /**
   * The temporal adjacency option of {@code adjacency.temporal}: {@code off}, {@code auto}, or
   * {@code eager:<table.property,...>}. The eager names are checked only for their form here; the
   * database open checks them against the catalog.
   */
  private static TemporalAdjacencyOptions temporalAdjacency(String value) {
    if (value.equals("off")) {
      return TemporalAdjacencyOptions.off();
    }
    if (value.equals("auto")) {
      return TemporalAdjacencyOptions.auto();
    }
    if (value.startsWith("eager:")) {
      List<String> names = new ArrayList<>();
      for (String name : value.substring("eager:".length()).split(",", -1)) {
        names.add(name.strip());
      }
      return TemporalAdjacencyOptions.eager(names);
    }
    throw new IllegalArgumentException(
        "'" + value + "' is not off, auto or eager:<table.property,...>");
  }

  /**
   * The optimizer rules of {@code optimizer.rules} and {@code optimizer.disabledRules}: each a
   * comma-separated list of built-in rule names to switch on or off, or empty for none. The names
   * are checked by the sequence they build.
   */
  private static OptimizerRules optimizerRules(String enabled, String disabled) {
    return OptimizerRules.of(ruleNames(enabled), ruleNames(disabled), List.of());
  }

  private static List<String> ruleNames(String value) {
    List<String> names = new ArrayList<>();
    if (!value.isEmpty()) {
      for (String name : value.split(",", -1)) {
        names.add(name.strip());
      }
    }
    return names;
  }

  /**
   * {@code settings} with the dominance switch of {@code values}; dominance keeps its default only
   * while result forms are on, since it needs them.
   */
  private static ExecutionOptions.TimeRespectingSettings withSwitches(
      ExecutionOptions.TimeRespectingSettings settings, Map<String, String> values) {
    String dominance = values.get("graph.timeRespecting.dominance");
    boolean resultForms = settings.resultForms();
    boolean dominanceDefault =
        resultForms && ExecutionOptions.TimeRespectingSettings.DEFAULTS.dominance();
    return new ExecutionOptions.TimeRespectingSettings(
        settings.sourceBatch(),
        resultForms,
        dominance == null ? dominanceDefault : booleanValue(dominance));
  }

  /**
   * The work directory of {@code work.directory}: an absolute path, with no spill quota beyond the
   * file system's space. The database spills under its {@code spill/} subdirectory, creating and
   * cleaning its own directory there at open; with {@code work.stageProfiles=true} it also keeps
   * stage profiles under {@code stage-profiles/}, shared by every fork that names the same
   * directory.
   */
  private static Path workDirectory(String value) {
    Path directory = Path.of(value);
    if (!directory.isAbsolute()) {
      throw new IllegalArgumentException("the work directory must be an absolute path: " + value);
    }
    return directory;
  }

  /** The {@code database.exclusiveReads} value of {@code values}, false when absent. */
  private static boolean exclusiveReads(Map<String, String> values) {
    String value = values.get("database.exclusiveReads");
    return value != null && booleanValue(value);
  }

  private static ExecutionOptions withDirectJoinDensity(ExecutionOptions execution, int density) {
    return new ExecutionOptions(
        execution.maxThreads(),
        execution.queryTimeout(),
        execution.joinTimeout(),
        execution.joinChunkShift(),
        execution.hashPartitionBits(),
        density,
        execution.directJoinEnabled(),
        execution.vectorIdHash(),
        execution.aggregateDirectorySlots(),
        execution.singleWorkerPipelines(),
        execution.executionRegion(),
        execution.regionSettings(),
        execution.rowsPerWorker(),
        execution.splitEveryNodeTable(),
        execution.vectorCapacity(),
        execution.timeRespecting(),
        execution.parallelWalkSources());
  }

  private static ExecutionOptions withVectorIdHash(ExecutionOptions execution, boolean vector) {
    return new ExecutionOptions(
        execution.maxThreads(),
        execution.queryTimeout(),
        execution.joinTimeout(),
        execution.joinChunkShift(),
        execution.hashPartitionBits(),
        execution.directJoinDensity(),
        execution.directJoinEnabled(),
        vector,
        execution.aggregateDirectorySlots(),
        execution.singleWorkerPipelines(),
        execution.executionRegion(),
        execution.regionSettings(),
        execution.rowsPerWorker(),
        execution.splitEveryNodeTable(),
        execution.vectorCapacity(),
        execution.timeRespecting(),
        execution.parallelWalkSources());
  }

  private static CodegenOptions withTieredThreshold(CodegenOptions codegen, int threshold) {
    return new CodegenOptions(
        codegen.mode(),
        threshold,
        codegen.cacheCapacity(),
        codegen.maxMethodBytes(),
        codegen.compileTimeout(),
        codegen.verify(),
        codegen.fault(),
        codegen.adaptiveTimeBudget(),
        codegen.compileThreads(),
        codegen.compileQueueCapacity(),
        codegen.warmUp(),
        codegen.stageSeed());
  }

  private static long longValue(String value) {
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException malformed) {
      throw new IllegalArgumentException("'" + value + "' is not a whole number");
    }
  }

  private static int intValue(String value) {
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException malformed) {
      throw new IllegalArgumentException("'" + value + "' is not a whole number");
    }
  }

  private static boolean booleanValue(String value) {
    return switch (value.toLowerCase(Locale.ROOT)) {
      case "true" -> true;
      case "false" -> false;
      default -> throw new IllegalArgumentException("'" + value + "' is not true or false");
    };
  }

  private static CodegenOptions.WarmUp warmUp(String value) {
    return switch (value.toLowerCase(Locale.ROOT)) {
      case "runs" -> CodegenOptions.WarmUp.RUNS;
      case "share" -> CodegenOptions.WarmUp.SHARE;
      default -> throw new IllegalArgumentException("'" + value + "' is not runs or share");
    };
  }
}
