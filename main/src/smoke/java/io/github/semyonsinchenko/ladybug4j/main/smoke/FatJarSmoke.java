package io.github.semyonsinchenko.ladybug4j.main.smoke;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.client.ClientSession;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;

/**
 * Smoke driver for the distributable jar, compiled against that jar alone and run on a class path
 * of the jar plus this class. Opens the committed {@code benchmark-small} fixture through {@link
 * ClientSession}, runs a filter query whose stage is emitted as a generated class at prepare time
 * under explicitly selected eager code generation, checks the profile for a generated region,
 * imports the rows through the Arrow C stream, and checks that every export is released.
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

  private static void run(Path fixture) throws Exception {
    try (BufferAllocator consumer = new RootAllocator();
        Database database =
            Database.open(
                fixture,
                DatabaseOptions.defaults()
                    .withCodegen(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER)));
        ClientSession session = ClientSession.over(database)) {
      long handle = session.prepare(FILTER_QUERY, 0);
      session.run(handle);
      List<Row> rows = new ArrayList<>();
      try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
        session.exportStream(handle, stream.memoryAddress());
        try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
          VectorSchemaRoot root = reader.getVectorSchemaRoot();
          check(
              root.getSchema().getFields().size() == 2
                  && root.getSchema().getFields().get(0).getName().equals("p.ID")
                  && root.getSchema().getFields().get(1).getName().equals("p.lastName"),
              "unexpected schema " + root.getSchema());
          while (reader.loadNextBatch()) {
            BigIntVector ids = (BigIntVector) root.getVector(0);
            LargeVarCharVector names = (LargeVarCharVector) root.getVector(1);
            for (int i = 0; i < root.getRowCount(); i++) {
              rows.add(new Row(ids.get(i), new String(names.get(i), StandardCharsets.UTF_8)));
            }
          }
        }
      }
      // The profile is complete once the stream was read to its end.
      try (ArrowArrayStream profile = ArrowArrayStream.allocateNew(consumer)) {
        session.profile(handle, profile.memoryAddress());
        long generatedBatches = generatedBatches(consumer, profile);
        check(generatedBatches > 0, "the profile reports no generated batches");
      }
      session.closeResult(handle);
      rows.sort(Comparator.comparingLong(Row::id));
      check(rows.equals(EXPECTED), "rows " + rows + " differ from " + EXPECTED);
      long resultBytes = database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
      check(resultBytes == 0, resultBytes + " client result bytes outlive their release");
    }
  }

  /** The sum of the {@code generated_batches} metric over every operator of the profile table. */
  private static long generatedBatches(BufferAllocator consumer, ArrowArrayStream profile)
      throws Exception {
    long sum = 0;
    try (ArrowReader reader = Data.importArrayStream(consumer, profile)) {
      VectorSchemaRoot root = reader.getVectorSchemaRoot();
      while (reader.loadNextBatch()) {
        LargeVarCharVector metrics = (LargeVarCharVector) root.getVector("metric");
        BigIntVector values = (BigIntVector) root.getVector("value");
        for (int i = 0; i < root.getRowCount(); i++) {
          String metric = new String(metrics.get(i), StandardCharsets.UTF_8);
          if (metric.equals("generated_batches") && !values.isNull(i)) {
            sum += values.get(i);
          }
        }
      }
    }
    return sum;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new IllegalStateException(message);
    }
  }
}
