package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The committed harness configuration {@code benchmark/harness/harness-config.json}: the classpath
 * copy is the committed file, every key the Java runner reads exists with its kind, every {@code
 * runner.*} key is read, and the readers no longer hard-code a value the file defines.
 */
class HarnessConfigTest {

  private static final Path ROOT = Path.of(System.getProperty("ladybug4j.rootDir"));
  private static final Path CONFIG = ROOT.resolve("benchmark/harness/harness-config.json");
  private static final Path SOURCES =
      ROOT.resolve("benchmark/src/main/java/io/github/semyonsinchenko/ladybug4j/benchmark");

  /** Literal forms of configured values that a reader must no longer contain, per source file. */
  private static final Map<String, List<String>> HARD_CODED =
      Map.of(
          "RunnerOptions.java",
          List.of(
              "Duration\\.of(Seconds|Millis|Minutes)\\(\\d+\\)",
              "(int|long) (forks|window|runs|seed) = \\d",
              "double spread = \\d",
              "Default: \\d+m?s\\.",
              "Default: 0\\.\\d",
              "Default: [1-9]\\d*\\.",
              "more than \\d+ times",
              "Above \\d+ runs",
              "\\d+-second parts",
              "slower than \\d"),
          "BenchmarkWorker.java",
          List.of(
              "QUIET_SPAN_NANOS = Duration",
              "QUIET_COMPILATION_MILLIS = \\d",
              "> \\d+(\\.\\d+)? \\* median"),
          "ExecutionSeries.java",
          List.of("COMPLETE = \\d"),
          "JitFacts.java",
          List.of("STORM_COMPILATIONS = \\d", "LISTED = \\d"),
          "LoadWorker.java",
          List.of("\\bSECONDS\\.toNanos\\(\\d+\\)", "in \\d+ s\"", "within \\d+ s "));

  @Test
  void theClasspathCopyIsTheCommittedFile() throws IOException {
    assertEquals(MiniJson.parse(Files.readString(CONFIG)), HarnessConfig.values());
  }

  @Test
  void everyKeyTheRunnerReadsHasItsKind() {
    for (Map.Entry<String, HarnessConfig.Kind> key : HarnessConfig.KEYS.entrySet()) {
      Object value = HarnessConfig.values().get(key.getKey());
      switch (key.getValue()) {
        case INTEGER -> assertTrue(value instanceof Long, key.getKey() + " = " + value);
        case NUMBER -> assertTrue(value instanceof Number, key.getKey() + " = " + value);
      }
    }
  }

  @Test
  void theRunnerReadsEveryRunnerKey() throws IOException {
    String sources = allSources();
    for (String key : HarnessConfig.values().keySet()) {
      if (key.startsWith("runner.")) {
        assertTrue(HarnessConfig.KEYS.containsKey(key), key + " is not in HarnessConfig.KEYS");
      }
    }
    for (String key : HarnessConfig.KEYS.keySet()) {
      assertTrue(sources.contains("\"" + key + "\""), key + " is read by no runner source");
    }
  }

  @Test
  void noReaderHardCodesAConfiguredValue() throws IOException {
    List<String> found = new ArrayList<>();
    for (Map.Entry<String, List<String>> file : HARD_CODED.entrySet()) {
      String source = Files.readString(SOURCES.resolve(file.getKey()));
      for (String literal : file.getValue()) {
        Matcher matcher = Pattern.compile(literal).matcher(source);
        if (matcher.find()) {
          found.add(file.getKey() + ": " + matcher.group());
        }
      }
    }
    assertEquals(List.of(), found);
  }

  @Test
  void theHelpHasNoUnfilledPlaceholder() {
    Matcher placeholder = Pattern.compile("\\{[A-Za-z]+\\}").matcher(RunnerOptions.HELP);
    assertFalse(placeholder.find(), () -> "unfilled " + placeholder.group());
    assertTrue(
        RunnerOptions.HELP.contains(
            "Default: " + HarnessConfig.integer("runner.default.windowRuns") + "."));
  }

  private static String allSources() throws IOException {
    StringBuilder all = new StringBuilder();
    try (var files = Files.list(SOURCES)) {
      for (Path file : files.sorted().toList()) {
        if (!file.getFileName().toString().equals("HarnessConfig.java")) {
          all.append(Files.readString(file));
        }
      }
    }
    return all.toString();
  }
}
