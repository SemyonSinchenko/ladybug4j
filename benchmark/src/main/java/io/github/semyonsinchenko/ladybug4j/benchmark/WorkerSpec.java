package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * What one worker JVM measures: one query in one mode, as fork {@code fork} (design D3 of change
 * 102). The controller writes it as a JSON file the worker reads.
 *
 * @param queryIndex the query's position in the query file
 * @param name the query's entry name
 * @param cypher the query text
 * @param parameters the query's parameter values as query file JSON, mapped by {@link
 *     BenchmarkParameters}
 * @param mode the execution mode
 * @param fork the fork index of this query and mode, from 0
 * @param database the database file
 * @param threads the engine's workers per query; 0 for the engine default
 * @param memoryBudgetBytes the engine's memory budget; 0 for the engine default
 * @param queryMemoryLimitBytes the engine's per-query memory limit; 0 for the engine default, no
 *     per-query limit
 * @param oneWorkerPerPipeline whether every pipeline runs one worker
 * @param executionRegion whether execution governors use one region per execution (the default)
 * @param warmupMin the minimum warm-up time
 * @param warmupMax the maximum warm-up time
 * @param window the warm-up runs whose spread decides stability
 * @param spread the largest relative spread of a stable window
 * @param runs the measured executions
 * @param measureMin the minimum measurement time, besides the runs
 * @param measureMax the maximum measurement time
 * @param recording the flight recording file of this fork; null records nothing beyond the
 *     compilation facts
 * @param engineOptions the measurement-only engine options of {@link EngineOptions}
 * @param coldOnly whether the fork stops after its cold run ({@code --cold-repeats})
 * @param series the timed executions after the cold run, without warm-up or stop rule ({@code
 *     --series}); 0 for the warm-up and measurement rules
 */
record WorkerSpec(
    int queryIndex,
    String name,
    String cypher,
    Map<String, Object> parameters,
    CodegenOptions.Mode mode,
    int fork,
    Path database,
    int threads,
    long memoryBudgetBytes,
    long queryMemoryLimitBytes,
    boolean oneWorkerPerPipeline,
    boolean executionRegion,
    Duration warmupMin,
    Duration warmupMax,
    int window,
    double spread,
    int runs,
    Duration measureMin,
    Duration measureMax,
    Path recording,
    Map<String, String> engineOptions,
    boolean coldOnly,
    int series) {

  /** The mode's name in the result document. */
  static String modeName(CodegenOptions.Mode mode) {
    return mode.name().toLowerCase(Locale.ROOT);
  }

  Map<String, Object> toJson() {
    Map<String, Object> json = new LinkedHashMap<>();
    json.put("queryIndex", queryIndex);
    json.put("name", name);
    json.put("cypher", cypher);
    json.put("parameters", parameters);
    json.put("mode", mode.name());
    json.put("fork", fork);
    json.put("database", database.toString());
    json.put("threads", threads);
    json.put("memoryBudgetBytes", memoryBudgetBytes);
    json.put("queryMemoryLimitBytes", queryMemoryLimitBytes);
    json.put("oneWorkerPerPipeline", oneWorkerPerPipeline);
    json.put("executionRegion", executionRegion);
    json.put("warmupMinNanos", warmupMin.toNanos());
    json.put("warmupMaxNanos", warmupMax.toNanos());
    json.put("window", window);
    json.put("spread", spread);
    json.put("runs", runs);
    json.put("measureMinNanos", measureMin.toNanos());
    json.put("measureMaxNanos", measureMax.toNanos());
    json.put("recording", recording == null ? null : recording.toString());
    json.put("engineOptions", new LinkedHashMap<String, Object>(engineOptions));
    json.put("coldOnly", coldOnly);
    json.put("series", series);
    return json;
  }

  @SuppressWarnings("unchecked")
  static WorkerSpec fromJson(Map<?, ?> json) {
    return new WorkerSpec(
        ((Number) json.get("queryIndex")).intValue(),
        (String) json.get("name"),
        (String) json.get("cypher"),
        (Map<String, Object>) json.get("parameters"),
        CodegenOptions.Mode.valueOf((String) json.get("mode")),
        ((Number) json.get("fork")).intValue(),
        Path.of((String) json.get("database")),
        ((Number) json.get("threads")).intValue(),
        ((Number) json.get("memoryBudgetBytes")).longValue(),
        ((Number) json.get("queryMemoryLimitBytes")).longValue(),
        (Boolean) json.get("oneWorkerPerPipeline"),
        (Boolean) json.get("executionRegion"),
        Duration.ofNanos(((Number) json.get("warmupMinNanos")).longValue()),
        Duration.ofNanos(((Number) json.get("warmupMaxNanos")).longValue()),
        ((Number) json.get("window")).intValue(),
        ((Number) json.get("spread")).doubleValue(),
        ((Number) json.get("runs")).intValue(),
        Duration.ofNanos(((Number) json.get("measureMinNanos")).longValue()),
        Duration.ofNanos(((Number) json.get("measureMaxNanos")).longValue()),
        json.get("recording") == null ? null : Path.of((String) json.get("recording")),
        (Map<String, String>) json.get("engineOptions"),
        (Boolean) json.get("coldOnly"),
        ((Number) json.get("series")).intValue());
  }
}
