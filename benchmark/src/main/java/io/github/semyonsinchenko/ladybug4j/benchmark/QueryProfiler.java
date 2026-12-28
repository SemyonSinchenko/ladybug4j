package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.ParseException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/**
 * Profiles one query: {@code --db <path> --query <text|@file> [--codegen interpreted|eager|tiered]
 * [--warmups <n>] --settings <ladybug4j.jfc> --perf-dir <dir>}.
 *
 * <p>Opens the database read-only, runs the warmups unrecorded, then prepares and executes the
 * query once under a JFR recording with the JDK {@code default} settings plus the Ladybug4j events.
 * Writes {@code query.jfr}, {@code summary.json}, and {@code summary.txt} into a new {@code
 * <perf-dir>/<yyyyMMdd-HHmmss>-profile/} directory. A failing query, an unsupported one included,
 * fails with its diagnostic and writes nothing.
 */
public final class QueryProfiler {

  /** The default number of unrecorded warmup runs. */
  static final int DEFAULT_WARMUPS = 3;

  private QueryProfiler() {}

  /** The validated arguments. */
  record Arguments(
      Path database,
      String query,
      CodegenOptions.Mode codegen,
      int warmups,
      Path settings,
      Path perfDir) {}

  public static void main(String[] args) throws IOException, ParseException {
    Arguments arguments;
    try {
      arguments = parse(args);
    } catch (IllegalArgumentException invalid) {
      System.err.println("profileQuery: " + invalid.getMessage());
      System.exit(2);
      return;
    }
    Path directory = run(arguments);
    System.out.print(Files.readString(directory.resolve("summary.txt")));
    System.out.println("\nprofile written to " + directory);
  }

  /**
   * Parses and validates {@code args}; reads an {@code @file} query. Opens nothing.
   *
   * @throws IllegalArgumentException naming a missing or invalid argument
   */
  static Arguments parse(String[] args) throws IOException {
    Map<String, String> values = new HashMap<>();
    for (int i = 0; i < args.length; i += 2) {
      if (!args[i].startsWith("--") || i + 1 >= args.length) {
        throw new IllegalArgumentException("expected --<name> <value> pairs, got " + args[i]);
      }
      values.put(args[i].substring(2), args[i + 1]);
    }
    for (String required : List.of("db", "query", "settings", "perf-dir")) {
      if (!values.containsKey(required) || values.get(required).isBlank()) {
        throw new IllegalArgumentException("missing required argument " + required);
      }
    }
    String query = values.get("query");
    if (query.startsWith("@")) {
      query = Files.readString(Path.of(query.substring(1))).strip();
    }
    CodegenOptions.Mode codegen = CodegenOptions.defaults().mode();
    if (values.containsKey("codegen")) {
      try {
        codegen = CodegenOptions.Mode.valueOf(values.get("codegen").toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException unknown) {
        throw new IllegalArgumentException(
            "codegen must be one of interpreted, eager, tiered, adaptive; got "
                + values.get("codegen"));
      }
    }
    int warmups = DEFAULT_WARMUPS;
    if (values.containsKey("warmups")) {
      try {
        warmups = Integer.parseInt(values.get("warmups"));
      } catch (NumberFormatException invalid) {
        warmups = -1;
      }
      if (warmups < 0) {
        throw new IllegalArgumentException(
            "warmups must be a non-negative integer, got " + values.get("warmups"));
      }
    }
    return new Arguments(
        Path.of(values.get("db")).toAbsolutePath(),
        query,
        codegen,
        warmups,
        Path.of(values.get("settings")),
        Path.of(values.get("perf-dir")));
  }

  /** Runs the profile and returns the result directory. */
  static Path run(Arguments arguments) throws IOException, ParseException {
    Map<String, String> settings =
        new HashMap<>(Configuration.getConfiguration("default").getSettings());
    settings.putAll(Configuration.create(arguments.settings()).getSettings());
    // No plan cache: the warm-ups would otherwise serve the profiled preparation, and the profile
    // attributes every prepare phase.
    DatabaseOptions options =
        DatabaseOptions.defaults()
            .withCodegen(CodegenOptions.defaults().withMode(arguments.codegen()))
            .withPlanCacheEntries(0);
    Path dump = Files.createTempFile("ladybug4j-profile", ".jfr");
    long allocatedBytes;
    try (Database database = Database.open(arguments.database(), options);
        Connection connection = database.connect()) {
      for (int i = 0; i < arguments.warmups(); i++) {
        readToEnd(connection.query(arguments.query()));
      }
      try (Recording recording = new Recording(settings)) {
        recording.setName("ladybug4j-profileQuery");
        long allocatedStart = allocatedBytesOfAllThreads();
        recording.start();
        readToEnd(connection.query(arguments.query()));
        recording.stop();
        allocatedBytes = allocatedBytesOfAllThreads() - allocatedStart;
        recording.dump(dump);
      }
    } catch (IOException | RuntimeException | Error failure) {
      Files.deleteIfExists(dump);
      throw failure;
    }
    List<RecordedEvent> events = new ArrayList<>(RecordingFile.readAllEvents(dump));
    events.sort(Comparator.comparing(RecordedEvent::getStartTime));
    ProfileSummary summary =
        ProfileSummary.from(
            new ProfileSummary.Inputs(
                arguments.database().toString(),
                arguments.query(),
                arguments.codegen().name().toLowerCase(Locale.ROOT),
                arguments.warmups(),
                System.getProperty("java.vm.vendor") + " " + System.getProperty("java.version"),
                allocatedBytes),
            events);
    Path directory = createRunDirectory(arguments.perfDir());
    Files.move(dump, directory.resolve("query.jfr"));
    Files.writeString(directory.resolve("summary.json"), summary.toJson());
    Files.writeString(directory.resolve("summary.txt"), summary.toText());
    return directory;
  }

  /** A new {@code <yyyyMMdd-HHmmss>-profile} directory; an existing one is never reused. */
  private static Path createRunDirectory(Path perfDir) throws IOException {
    Files.createDirectories(perfDir);
    String stamp =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC)
            .format(Instant.now());
    Path candidate = perfDir.resolve(stamp + "-profile");
    for (int suffix = 2; ; suffix++) {
      try {
        return Files.createDirectory(candidate);
      } catch (java.nio.file.FileAlreadyExistsException taken) {
        candidate = perfDir.resolve(stamp + "-profile-" + suffix);
      }
    }
  }

  /**
   * Heap bytes every live JVM thread allocated so far. Over all threads, so JFR's own threads are
   * included; the summary labels the delta accordingly.
   */
  /**
   * Reads every batch, so the profiled query runs to its end; closing a stream before its end would
   * cancel the execution instead.
   */
  private static void readToEnd(QueryResult result) {
    try (result) {
      for (var batch = result.next(); batch != null; batch = result.next()) {
        batch.close();
      }
    }
  }

  private static long allocatedBytesOfAllThreads() {
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long total = 0;
    for (long bytes : threads.getThreadAllocatedBytes(threads.getAllThreadIds())) {
      if (bytes > 0) {
        total += bytes;
      }
    }
    return total;
  }
}
