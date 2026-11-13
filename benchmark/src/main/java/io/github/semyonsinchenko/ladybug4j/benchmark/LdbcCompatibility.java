package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.benchmark.ResultComparator.Expected;
import io.github.semyonsinchenko.ladybug4j.benchmark.ResultComparator.OrderKey;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The LDBC SF0.1 compatibility check: {@code --db <path> --manifest <datasets-manifest.json>
 * [--threads <n,...>] [--execution-region true|false]}. With {@code --execution-region false},
 * every execution governor gives each owner its own arena instead of the default execution region
 * (change 124.8).
 *
 * <p>Opens the database read-only once per worker count (1 and 4 by default) and runs every table
 * count and query of the manifest's SF0.1 results, printing one line per entry and worker count:
 * {@code PASS}, {@code FAIL}, {@code EXCLUDED}, or {@code KNOWN}. A failure does not stop the run.
 * An excluded entry passes only while it fails at prepare with its listed diagnostic; a known
 * failure fails the check once it matches. The database files are hashed before and after the run,
 * and any change fails the check. {@link #main} exits 1 on any failure and 2 on invalid arguments.
 */
public final class LdbcCompatibility {

  /** The default worker counts. */
  static final List<Integer> DEFAULT_THREADS = List.of(1, 4);

  private LdbcCompatibility() {}

  /** The validated arguments. */
  record Arguments(Path database, Path manifest, List<Integer> threads, boolean executionRegion) {}

  /**
   * One manifest entry.
   *
   * @param excludedDiagnostic the diagnostic an excluded entry fails with at prepare, or null
   * @param knownFailureChange the follow-up change that owns a known failure, such as {@code 47.1},
   *     or null
   */
  record Entry(
      String name,
      String query,
      Expected expected,
      String excludedDiagnostic,
      String knownFailureChange,
      String knownFailureReason) {}

  /** The outcome of one entry with one worker count. */
  enum Outcome {
    PASS,
    FAIL,
    EXCLUDED,
    KNOWN
  }

  /** The tally of a run; {@link #failures} decides the exit code. */
  record Summary(int passed, int failures, int excluded, int known) {}

  public static void main(String[] args) throws IOException {
    Arguments arguments;
    try {
      arguments = parse(args);
    } catch (IllegalArgumentException invalid) {
      System.err.println("ldbcCompatibility: " + invalid.getMessage());
      System.exit(2);
      return;
    }
    Summary summary = run(arguments, System.out);
    System.exit(summary.failures() == 0 ? 0 : 1);
  }

  /**
   * Parses and validates {@code args}. Opens nothing.
   *
   * @throws IllegalArgumentException naming a missing or invalid argument
   */
  static Arguments parse(String[] args) {
    Map<String, String> values = new HashMap<>();
    for (int i = 0; i < args.length; i += 2) {
      if (!args[i].startsWith("--") || i + 1 >= args.length) {
        throw new IllegalArgumentException("expected --<name> <value> pairs, got " + args[i]);
      }
      values.put(args[i].substring(2), args[i + 1]);
    }
    for (String required : List.of("db", "manifest")) {
      if (!values.containsKey(required) || values.get(required).isBlank()) {
        throw new IllegalArgumentException("missing required argument " + required);
      }
    }
    List<Integer> threads = DEFAULT_THREADS;
    if (values.containsKey("threads")) {
      threads = new ArrayList<>();
      for (String part : values.get("threads").split(",", -1)) {
        int count;
        try {
          count = Integer.parseInt(part.strip());
        } catch (NumberFormatException invalid) {
          count = 0;
        }
        if (count <= 0) {
          throw new IllegalArgumentException(
              "threads must be a comma-separated list of positive integers, got "
                  + values.get("threads"));
        }
        threads.add(count);
      }
    }
    String region = values.getOrDefault("execution-region", "true");
    if (!region.equals("true") && !region.equals("false")) {
      throw new IllegalArgumentException("execution-region must be true or false, got " + region);
    }
    return new Arguments(
        Path.of(values.get("db")).toAbsolutePath(),
        Path.of(values.get("manifest")),
        List.copyOf(threads),
        region.equals("true"));
  }

  /** Runs the check, printing one line per entry and worker count and a summary to {@code out}. */
  static Summary run(Arguments arguments, PrintStream out) throws IOException {
    List<Entry> entries = entries(Files.readString(arguments.manifest()));
    Map<String, Expected> expected = new LinkedHashMap<>();
    for (Entry entry : entries) {
      if (entry.expected() != null) {
        expected.put(entry.name(), entry.expected());
      }
    }
    if (!Files.isRegularFile(arguments.database())) {
      throw new IllegalArgumentException("no database file at " + arguments.database());
    }
    Map<String, String> before = fingerprint(arguments.database());
    int[] tally = new int[Outcome.values().length];
    for (int threads : arguments.threads()) {
      String workers = threads + (threads == 1 ? " worker" : " workers");
      ExecutionOptions execution = ExecutionOptions.withThreads(threads);
      if (!arguments.executionRegion()) {
        execution = execution.withExecutionRegion(false);
      }
      DatabaseOptions options = DatabaseOptions.defaults().withExecution(execution);
      try (Database database = Database.open(arguments.database(), options);
          Connection connection = database.connect()) {
        for (Entry entry : entries) {
          Outcome outcome = check(entry, expected, connection, workers, out);
          tally[outcome.ordinal()]++;
        }
      } catch (RuntimeException failure) {
        out.println("FAIL     opening the database with " + workers + ": " + describe(failure));
        tally[Outcome.FAIL.ordinal()]++;
      }
    }
    if (!fingerprint(arguments.database()).equals(before)) {
      out.println("FAIL     the database files changed during the check");
      tally[Outcome.FAIL.ordinal()]++;
    }
    Summary summary =
        new Summary(
            tally[Outcome.PASS.ordinal()],
            tally[Outcome.FAIL.ordinal()],
            tally[Outcome.EXCLUDED.ordinal()],
            tally[Outcome.KNOWN.ordinal()]);
    out.println(
        summary.passed()
            + " passed, "
            + summary.failures()
            + " failed, "
            + summary.excluded()
            + " excluded, "
            + summary.known()
            + " known failures");
    return summary;
  }

  private static Outcome check(
      Entry entry,
      Map<String, Expected> expected,
      Connection connection,
      String workers,
      PrintStream out) {
    String label = entry.name() + " with " + workers;
    if (entry.excludedDiagnostic() != null) {
      return checkExcluded(entry, connection, label, out);
    }
    Optional<String> difference;
    int rowCount = -1;
    try {
      List<List<String>> rows = execute(connection, entry.query());
      rowCount = rows.size();
      difference = ResultComparator.difference(entry.expected(), expected, rows);
    } catch (RuntimeException failure) {
      difference = Optional.of(describe(failure));
    }
    if (entry.knownFailureChange() != null) {
      if (difference.isEmpty()) {
        out.println(
            "FAIL     "
                + label
                + ": matches its native result now; remove its known-failure entry (change "
                + entry.knownFailureChange()
                + ")");
        return Outcome.FAIL;
      }
      out.println(
          "KNOWN    "
              + label
              + ": change "
              + entry.knownFailureChange()
              + " ("
              + entry.knownFailureReason()
              + "): "
              + difference.get());
      return Outcome.KNOWN;
    }
    if (difference.isPresent()) {
      out.println("FAIL     " + label + ": " + difference.get());
      return Outcome.FAIL;
    }
    out.println("PASS     " + label + " (" + rowCount + (rowCount == 1 ? " row)" : " rows)"));
    return Outcome.PASS;
  }

  private static Outcome checkExcluded(
      Entry entry, Connection connection, String label, PrintStream out) {
    try {
      connection.prepare(entry.query());
    } catch (UnsupportedFeatureException unsupported) {
      if (unsupported.diagnosticId().equals(entry.excludedDiagnostic())) {
        out.println("EXCLUDED " + label + ": fails at prepare with " + entry.excludedDiagnostic());
        return Outcome.EXCLUDED;
      }
      out.println(
          "FAIL     "
              + label
              + ": excluded for "
              + entry.excludedDiagnostic()
              + " but fails with "
              + unsupported.diagnosticId());
      return Outcome.FAIL;
    } catch (RuntimeException failure) {
      out.println(
          "FAIL     "
              + label
              + ": excluded for "
              + entry.excludedDiagnostic()
              + " but fails with "
              + describe(failure));
      return Outcome.FAIL;
    }
    out.println(
        "FAIL     "
            + label
            + ": no longer fails with "
            + entry.excludedDiagnostic()
            + "; capture and record its native result (make ldbc-capture) and remove its"
            + " exclusion");
    return Outcome.FAIL;
  }

  /** Every row of {@code query}, rendered as native renders it; reads the stream to its end. */
  private static List<List<String>> execute(Connection connection, String query) {
    List<List<String>> rows = new ArrayList<>();
    try (QueryResult result = connection.query(query)) {
      for (ResultBatch next = result.next(); next != null; next = result.next()) {
        try (ResultBatch batch = next) {
          for (int row = 0; row < batch.rowCount(); row++) {
            List<String> values = new ArrayList<>(batch.columnCount());
            for (int column = 0; column < batch.columnCount(); column++) {
              values.add(ResultComparator.render(batch, row, column));
            }
            rows.add(values);
          }
        }
      }
    }
    return rows;
  }

  private static String describe(RuntimeException failure) {
    if (failure instanceof UnsupportedFeatureException unsupported) {
      return "unsupported " + unsupported.diagnosticId() + ": " + failure.getMessage();
    }
    return failure.getClass().getSimpleName() + ": " + failure.getMessage();
  }

  /**
   * The entries of the manifest's SF0.1 results, in manifest order.
   *
   * @throws IllegalArgumentException when the manifest has no SF0.1 results
   */
  @SuppressWarnings("unchecked")
  static List<Entry> entries(String manifestText) {
    Map<String, Object> manifest = (Map<String, Object>) MiniJson.parse(manifestText);
    Map<String, Object> results = null;
    for (Object scale : (List<Object>) manifest.get("ldbc")) {
      Map<String, Object> entry = (Map<String, Object>) scale;
      if ("0.1".equals(entry.get("scale"))) {
        results = (Map<String, Object>) entry.get("results");
      }
    }
    if (results == null) {
      throw new IllegalArgumentException("the manifest has no SF0.1 results");
    }
    List<Entry> entries = new ArrayList<>();
    for (Object item : (List<Object>) results.get("entries")) {
      Map<String, Object> entry = (Map<String, Object>) item;
      String name = (String) entry.get("name");
      Map<String, Object> excluded = (Map<String, Object>) entry.get("excluded");
      Map<String, Object> knownFailure = (Map<String, Object>) entry.get("knownFailure");
      Expected expected = null;
      if (excluded == null) {
        List<List<String>> rows = new ArrayList<>();
        for (Object row : (List<Object>) entry.get("rows")) {
          List<String> values = new ArrayList<>();
          for (Object value : (List<Object>) row) {
            values.add((String) value);
          }
          rows.add(values);
        }
        List<OrderKey> ordered = new ArrayList<>();
        if (entry.containsKey("ordered")) {
          for (Object key : (List<Object>) entry.get("ordered")) {
            Map<String, Object> fields = (Map<String, Object>) key;
            ordered.add(
                new OrderKey(
                    ((Number) fields.get("column")).intValue(),
                    Boolean.TRUE.equals(fields.get("descending"))));
          }
        }
        expected =
            new Expected(
                name,
                rows,
                List.copyOf(ordered),
                (String) entry.get("uncapped"),
                (String) entry.get("full"));
      }
      entries.add(
          new Entry(
              name,
              (String) entry.get("query"),
              expected,
              excluded == null ? null : (String) excluded.get("diagnosticId"),
              knownFailure == null ? null : (String) knownFailure.get("change"),
              knownFailure == null ? null : (String) knownFailure.get("reason")));
    }
    return entries;
  }

  /**
   * The SHA-256 of the database file and of every file next to it whose name starts with the
   * database name and a dot, such as a WAL, by file name.
   */
  static Map<String, String> fingerprint(Path database) throws IOException {
    Map<String, String> hashes = new TreeMap<>();
    hashes.put(database.getFileName().toString(), sha256(database));
    String prefix = database.getFileName() + ".";
    try (DirectoryStream<Path> siblings =
        Files.newDirectoryStream(database.toAbsolutePath().getParent(), prefix + "*")) {
      for (Path sibling : siblings) {
        hashes.put(sibling.getFileName().toString(), sha256(sibling));
      }
    }
    return hashes;
  }

  private static String sha256(Path file) throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException missing) {
      throw new IllegalStateException(missing);
    }
    if (Files.isDirectory(file)) {
      return "directory";
    }
    byte[] buffer = new byte[1 << 20];
    try (InputStream in = Files.newInputStream(file)) {
      for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
        digest.update(buffer, 0, read);
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }
}
