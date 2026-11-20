package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * The session-tunable constants of the measurement harness, read from the one committed harness
 * configuration {@code benchmark/harness/harness-config.json}. The benchmark build copies that file
 * into the main resources under {@link #RESOURCE}, so the runner, its forks and the benchmark jar
 * read it from the classpath and never from the source tree. The Python kit and the JMH presets of
 * build-logic read the same file.
 *
 * <p>Every key this class reads is listed in {@link #KEYS}; a missing key or a value of the wrong
 * type fails class initialization, naming the key.
 */
final class HarnessConfig {

  /** The classpath location of the copied configuration. */
  static final String RESOURCE =
      "io/github/semyonsinchenko/ladybug4j/benchmark/harness-config.json";

  static final String SCHEMA = "ladybug4j.harness-config/1";

  /** The kind of value a key holds. */
  enum Kind {
    INTEGER,
    NUMBER
  }

  /** Every key the Java runner reads, with the kind of its value. */
  static final Map<String, Kind> KEYS =
      Map.ofEntries(
          Map.entry("runner.default.forks", Kind.INTEGER),
          Map.entry("runner.default.warmupMinMillis", Kind.INTEGER),
          Map.entry("runner.default.warmupMaxMillis", Kind.INTEGER),
          Map.entry("runner.default.windowRuns", Kind.INTEGER),
          Map.entry("runner.default.spread", Kind.NUMBER),
          Map.entry("runner.default.runs", Kind.INTEGER),
          Map.entry("runner.default.measureMinMillis", Kind.INTEGER),
          Map.entry("runner.default.measureMaxMillis", Kind.INTEGER),
          Map.entry("runner.default.forkTimeoutMillis", Kind.INTEGER),
          Map.entry("runner.default.seed", Kind.INTEGER),
          Map.entry("runner.default.loadWarmupMillis", Kind.INTEGER),
          Map.entry("runner.default.loadMeasureMillis", Kind.INTEGER),
          Map.entry("runner.warmup.quietSpanMillis", Kind.INTEGER),
          Map.entry("runner.warmup.quietCompilationMillis", Kind.INTEGER),
          Map.entry("runner.series.completeExecutions", Kind.INTEGER),
          Map.entry("runner.slowExecution.medianFactor", Kind.NUMBER),
          Map.entry("runner.jit.stormTopTierCompilations", Kind.INTEGER),
          Map.entry("runner.jit.listedEntries", Kind.INTEGER),
          Map.entry("runner.load.throughputWindowMillis", Kind.INTEGER),
          Map.entry("runner.load.joinTimeoutMillis", Kind.INTEGER));

  private static final Map<String, Object> VALUES = load();

  private HarnessConfig() {}

  /** The whole parsed configuration, for tests. */
  static Map<String, Object> values() {
    return VALUES;
  }

  /** The integer value of {@code key}, which must be in {@link #KEYS} as an integer. */
  static long integer(String key) {
    require(key, Kind.INTEGER);
    return (Long) VALUES.get(key);
  }

  /** {@link #integer} as an {@code int}; fails when the value does not fit. */
  static int smallInteger(String key) {
    return Math.toIntExact(integer(key));
  }

  /** The value of {@code key} in milliseconds as a duration. */
  static Duration millis(String key) {
    return Duration.ofMillis(integer(key));
  }

  /** The numeric value of {@code key}, which must be in {@link #KEYS} as a number. */
  static double number(String key) {
    require(key, Kind.NUMBER);
    return ((Number) VALUES.get(key)).doubleValue();
  }

  private static void require(String key, Kind kind) {
    if (KEYS.get(key) != kind) {
      throw new IllegalArgumentException("harness configuration key " + key + " is not a " + kind);
    }
  }

  private static Map<String, Object> load() {
    String text;
    try (InputStream in = HarnessConfig.class.getClassLoader().getResourceAsStream(RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException("the harness configuration " + RESOURCE + " is missing");
      }
      text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
    @SuppressWarnings("unchecked")
    Map<String, Object> values = (Map<String, Object>) MiniJson.parse(text);
    if (!SCHEMA.equals(values.get("schema"))) {
      throw new IllegalStateException("the harness configuration's schema is not " + SCHEMA);
    }
    for (Map.Entry<String, Kind> key : KEYS.entrySet()) {
      Object value = values.get(key.getKey());
      boolean valid =
          switch (key.getValue()) {
            case INTEGER -> value instanceof Long number && number >= 0;
            case NUMBER -> value instanceof Number number && number.doubleValue() >= 0;
          };
      if (!valid) {
        throw new IllegalStateException(
            "the harness configuration has no "
                + key.getValue()
                + " of at least 0 under "
                + key.getKey()
                + ", found "
                + value);
      }
    }
    return Map.copyOf(values);
  }
}
