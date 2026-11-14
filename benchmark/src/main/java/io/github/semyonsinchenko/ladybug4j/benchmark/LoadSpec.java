package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What one load-mode worker JVM runs: every query of the query file in one mode from {@code
 * clients} connections (change 104.7, design D3). The controller writes it as a JSON file the
 * worker reads; the key {@code clients} tells it apart from a {@link WorkerSpec}.
 *
 * @param names the query names, in query file order
 * @param cyphers the query texts, in query file order
 * @param parameters each query's parameter values as query file JSON, in query file order
 * @param mode the execution mode
 * @param database the database file
 * @param threads the engine's workers per query; 0 for the engine default
 * @param memoryBudgetBytes the engine's memory budget; 0 for the engine default
 * @param queryMemoryLimitBytes the engine's per-query memory limit; 0 for the engine default, no
 *     per-query limit
 * @param oneWorkerPerPipeline whether every pipeline runs one worker
 * @param executionRegion whether execution governors use one region per execution (the default)
 * @param clients the client count, at least 1
 * @param seed the client order seed
 * @param warmup the time before measuring
 * @param measure the measured time
 * @param engineOptions the measurement-only engine options of {@link EngineOptions}
 */
record LoadSpec(
    List<String> names,
    List<String> cyphers,
    List<Map<String, Object>> parameters,
    CodegenOptions.Mode mode,
    Path database,
    int threads,
    long memoryBudgetBytes,
    long queryMemoryLimitBytes,
    boolean oneWorkerPerPipeline,
    boolean executionRegion,
    int clients,
    long seed,
    Duration warmup,
    Duration measure,
    Map<String, String> engineOptions) {

  LoadSpec {
    names = List.copyOf(names);
    cyphers = List.copyOf(cyphers);
    parameters = List.copyOf(parameters);
    if (names.isEmpty()
        || names.size() != cyphers.size()
        || names.size() != parameters.size()
        || clients < 1) {
      throw new IllegalArgumentException(
          names.size() + " names, " + cyphers.size() + " texts, " + clients + " clients");
    }
  }

  /** Whether {@code json} is a load spec rather than a {@link WorkerSpec}. */
  static boolean isLoad(Map<?, ?> json) {
    return json.containsKey("clients");
  }

  Map<String, Object> toJson() {
    Map<String, Object> json = new LinkedHashMap<>();
    json.put("names", new ArrayList<Object>(names));
    json.put("cyphers", new ArrayList<Object>(cyphers));
    json.put("parameters", new ArrayList<Object>(parameters));
    json.put("mode", mode.name());
    json.put("database", database.toString());
    json.put("threads", threads);
    json.put("memoryBudgetBytes", memoryBudgetBytes);
    json.put("queryMemoryLimitBytes", queryMemoryLimitBytes);
    json.put("oneWorkerPerPipeline", oneWorkerPerPipeline);
    json.put("executionRegion", executionRegion);
    json.put("clients", clients);
    json.put("seed", seed);
    json.put("warmupNanos", warmup.toNanos());
    json.put("measureNanos", measure.toNanos());
    json.put("engineOptions", new LinkedHashMap<String, Object>(engineOptions));
    return json;
  }

  @SuppressWarnings("unchecked")
  static LoadSpec fromJson(Map<?, ?> json) {
    List<String> names = new ArrayList<>();
    for (Object name : (List<?>) json.get("names")) {
      names.add((String) name);
    }
    List<String> cyphers = new ArrayList<>();
    for (Object cypher : (List<?>) json.get("cyphers")) {
      cyphers.add((String) cypher);
    }
    List<Map<String, Object>> parameters = new ArrayList<>();
    for (Object values : (List<?>) json.get("parameters")) {
      parameters.add((Map<String, Object>) values);
    }
    return new LoadSpec(
        names,
        cyphers,
        parameters,
        CodegenOptions.Mode.valueOf((String) json.get("mode")),
        Path.of((String) json.get("database")),
        ((Number) json.get("threads")).intValue(),
        ((Number) json.get("memoryBudgetBytes")).longValue(),
        ((Number) json.get("queryMemoryLimitBytes")).longValue(),
        (Boolean) json.get("oneWorkerPerPipeline"),
        (Boolean) json.get("executionRegion"),
        ((Number) json.get("clients")).intValue(),
        ((Number) json.get("seed")).longValue(),
        Duration.ofNanos(((Number) json.get("warmupNanos")).longValue()),
        Duration.ofNanos(((Number) json.get("measureNanos")).longValue()),
        (Map<String, String>) json.get("engineOptions"));
  }
}
