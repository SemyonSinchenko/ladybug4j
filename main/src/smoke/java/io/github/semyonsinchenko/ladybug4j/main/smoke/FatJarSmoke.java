package io.github.semyonsinchenko.ladybug4j.main.smoke;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.client.ClientSession;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Smoke driver for the distributable jar, compiled against that jar alone and run on a class path
 * of the jar plus this class. Opens the committed {@code benchmark-small} fixture through {@link
 * ClientSession}, runs a filter query whose stage is emitted as a generated class at prepare time
 * under explicitly selected eager code generation, checks the profile for a generated region,
 * imports the rows through the Arrow C stream with plain FFM ({@link CStreams}; the jar carries no
 * Arrow library), and checks that every export is released.
 *
 * <p>Arguments: the fixture database directory and the watchdog timeout in seconds. Exits 0 on
 * success, {@value #EXIT_MISMATCH} on any failure, and {@value #EXIT_WATCHDOG} when the watchdog
 * halts the JVM.
 */
public final class FatJarSmoke {

  static final int EXIT_MISMATCH = 1;
  static final int EXIT_WATCHDOG = 3;

  /**
   * A prefix test has no statistics estimate, so the scan keeps it sampled and the filter above
   * stays a generated region; an equality would be owned by the scan. Every first name has three
   * digits, so the prefix keeps exactly the persons named {@code First001}.
   */
  private static final String FILTER_QUERY =
      "MATCH (p:Person) WHERE p.firstName STARTS WITH 'First001' RETURN p.ID, p.lastName";

  /**
   * Hand-checked against the fixture generator ({@code tools/generate-optimizer-fixtures.py},
   * {@code node_rows} under its seed): every Person with first name {@code First001}, by ID.
   */
  private static final List<Row> EXPECTED =
      List.of(
          new Row(1000042, "Last237"),
          new Row(1000043, "Last000"),
          new Row(1000079, "Last030"),
          new Row(1000104, "Last042"),
          new Row(1000109, "Last000"),
          new Row(1000120, "Last151"),
          new Row(1000130, "Last250"),
          new Row(1000160, "Last096"),
          new Row(1000170, "Last006"),
          new Row(1000182, "Last236"),
          new Row(1000189, "Last352"));

  record Row(long id, String lastName) {}

  private FatJarSmoke() {}

  public static void main(String[] args) {
    if (args.length != 2) {
      System.err.println("FatJarSmoke: usage: <fixture-database> <watchdog-seconds>");
      System.exit(EXIT_MISMATCH);
    }
    startWatchdog(Long.parseLong(args[1]));
    try {
      run(Path.of(args[0]));
    } catch (Throwable failure) {
      System.err.println("FatJarSmoke: FAILED");
      failure.printStackTrace();
      System.exit(EXIT_MISMATCH);
    }
    System.out.println("FatJarSmoke: OK");
    System.exit(0);
  }

  private static void startWatchdog(long seconds) {
    Thread watchdog =
        new Thread(
            () -> {
              try {
                Thread.sleep(seconds * 1000);
              } catch (InterruptedException interrupted) {
                return;
              }
              System.err.println("FatJarSmoke: watchdog halted the JVM after " + seconds + " s");
              Runtime.getRuntime().halt(EXIT_WATCHDOG);
            },
            "fat-jar-smoke-watchdog");
    watchdog.setDaemon(true);
    watchdog.start();
  }

  private static void run(Path fixture) throws Throwable {
    try (Database database =
            Database.open(
                fixture,
                DatabaseOptions.defaults()
                    .withCodegen(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER)));
        ClientSession session = ClientSession.over(database)) {
      long handle = session.prepare(FILTER_QUERY, 0);
      session.run(handle);
      List<Row> rows = new ArrayList<>();
      try (CStreams.Reader reader =
          CStreams.Reader.open(address -> session.exportStream(handle, address))) {
        check(
            reader.names().equals(List.of("p.ID", "p.lastName")),
            "unexpected columns " + reader.names());
        while (reader.next()) {
          for (long i = 0; i < reader.rows(); i++) {
            rows.add(new Row(reader.int64(0, i), reader.largeUtf8(1, i)));
          }
        }
      }
      // The profile is complete once the stream was read to its end.
      long generatedBatches = 0;
      try (CStreams.Reader profile =
          CStreams.Reader.open(address -> session.profile(handle, address))) {
        int metric = profile.names().indexOf("metric");
        int value = profile.names().indexOf("value");
        while (profile.next()) {
          for (long i = 0; i < profile.rows(); i++) {
            if (profile.largeUtf8(metric, i).equals("generated_batches")
                && profile.valid(value, i)) {
              generatedBatches += profile.int64(value, i);
            }
          }
        }
      }
      check(generatedBatches > 0, "the profile reports no generated batches");
      session.closeResult(handle);
      rows.sort(Comparator.comparingLong(Row::id));
      check(rows.equals(EXPECTED), "rows " + rows + " differ from " + EXPECTED);
      long resultBytes = database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
      check(resultBytes == 0, resultBytes + " client result bytes outlive their release");
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new IllegalStateException(message);
    }
  }
}
