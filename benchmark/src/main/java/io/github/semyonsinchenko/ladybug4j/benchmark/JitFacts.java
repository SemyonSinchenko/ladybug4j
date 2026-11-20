package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The JIT facts of one fork (change 124.11, design D4), collected from its flight recording: the
 * deoptimizations by method and reason, the compilations of the most compiled methods, the
 * compilation failures, and the recompilation storm - every method compiled at the top tier more
 * than {@link #STORM_COMPILATIONS} times, the signature of a kernel that C2 keeps recompiling after
 * a trap.
 */
final class JitFacts {

  /**
   * A method compiled at the top tier more often than this is a recompilation storm; from the
   * harness configuration.
   */
  static final int STORM_COMPILATIONS =
      HarnessConfig.smallInteger("runner.jit.stormTopTierCompilations");

  /**
   * The number of entries each list keeps, the most frequent first; from the harness configuration.
   */
  static final int LISTED = HarnessConfig.smallInteger("runner.jit.listedEntries");

  private static final int TOP_TIER = 4;

  private final Map<String, int[]> compilations = new HashMap<>();
  private final Map<List<String>, Integer> deoptimizations = new HashMap<>();
  private final Map<Long, String> methodsByCompileId = new HashMap<>();
  private final List<Long> failureIds = new ArrayList<>();
  private final List<String> failureMessages = new ArrayList<>();
  private long deoptimizationCount;
  private long failureCount;

  /** Records one compilation of {@code method} at {@code level} (1-3 C1, 4 C2). */
  void addCompilation(long compileId, String method, int level) {
    methodsByCompileId.put(compileId, method);
    int[] counts = compilations.computeIfAbsent(method, ignored -> new int[2]);
    counts[0]++;
    if (level == TOP_TIER) {
      counts[1]++;
    }
  }

  /** Records one deoptimization of compiled code of {@code method} for {@code reason}. */
  void addDeoptimization(String method, String reason) {
    deoptimizationCount++;
    deoptimizations.merge(List.of(method, reason), 1, Integer::sum);
  }

  /**
   * Records one compilation failure; its method is the one whose compilation carries {@code
   * compileId}, in any order of the events, or null when the recording holds no such compilation.
   */
  void addFailure(long compileId, String message) {
    failureCount++;
    if (failureIds.size() < LISTED) {
      failureIds.add(compileId);
      failureMessages.add(message);
    }
  }

  /** The fork's {@code jit} object of the result document. */
  Map<String, Object> toJson() {
    List<Map<String, Object>> deoptimized = new ArrayList<>();
    deoptimizations.entrySet().stream()
        .sorted(
            Map.Entry.<List<String>, Integer>comparingByValue()
                .reversed()
                .thenComparing(entry -> String.join(" ", entry.getKey())))
        .limit(LISTED)
        .forEach(
            entry -> {
              Map<String, Object> item = new LinkedHashMap<>();
              item.put("method", entry.getKey().get(0));
              item.put("reason", entry.getKey().get(1));
              item.put("count", entry.getValue());
              deoptimized.add(item);
            });
    Comparator<Map.Entry<String, int[]>> byCompilations =
        Comparator.<Map.Entry<String, int[]>>comparingInt(entry -> entry.getValue()[0])
            .reversed()
            .thenComparing(Map.Entry::getKey);
    List<Map<String, Object>> compiled = new ArrayList<>();
    compilations.entrySet().stream()
        .sorted(byCompilations)
        .limit(LISTED)
        .forEach(entry -> compiled.add(compilation(entry)));
    List<Map<String, Object>> storm = new ArrayList<>();
    compilations.entrySet().stream()
        .filter(entry -> entry.getValue()[1] > STORM_COMPILATIONS)
        .sorted(
            Comparator.<Map.Entry<String, int[]>>comparingInt(entry -> entry.getValue()[1])
                .reversed()
                .thenComparing(Map.Entry::getKey))
        .forEach(entry -> storm.add(compilation(entry)));
    Map<String, Object> json = new LinkedHashMap<>();
    json.put("deoptimizationCount", deoptimizationCount);
    json.put("deoptimizations", deoptimized);
    json.put("compilations", compiled);
    json.put("failureCount", failureCount);
    List<Map<String, Object>> failures = new ArrayList<>();
    for (int i = 0; i < failureIds.size(); i++) {
      Map<String, Object> failure = new LinkedHashMap<>();
      failure.put("method", methodsByCompileId.get(failureIds.get(i)));
      failure.put("message", failureMessages.get(i));
      failures.add(failure);
    }
    json.put("failures", failures);
    json.put("recompilationStorm", storm);
    return json;
  }

  private static Map<String, Object> compilation(Map.Entry<String, int[]> entry) {
    Map<String, Object> item = new LinkedHashMap<>();
    item.put("method", entry.getKey());
    item.put("count", entry.getValue()[0]);
    item.put("topTierCount", entry.getValue()[1]);
    return item;
  }
}
