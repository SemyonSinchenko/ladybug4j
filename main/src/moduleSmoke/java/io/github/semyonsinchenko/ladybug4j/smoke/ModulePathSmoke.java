package io.github.semyonsinchenko.ladybug4j.smoke;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.api.Connection;
import io.github.semyonsinchenko.ladybug4j.api.Database;
import io.github.semyonsinchenko.ladybug4j.api.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.api.QueryResult;
import io.github.semyonsinchenko.ladybug4j.arrow.ArrowResults;
import io.github.semyonsinchenko.ladybug4j.main.client.ClientSession;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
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
 * Smoke driver for the per-module jars on the module path. It runs on the class path, so it reads
 * only exported packages: the public {@code api} package, plus {@code main.client}, which the
 * launch adds with {@code --add-exports} as a module-path embedding of the Python package would. It
 * proves the module descriptors and their qualified exports at run time: the public API reads a
 * filter query as Arrow batches, and a client session runs it with eager code generation and checks
 * the profile for generated batches, which only a stage class defined inside the {@code codegen}
 * module produces.
 *
 * <p>With {@code interpreted}, the launch leaves the optional {@code codegen}, {@code tools} and
 * regex engine ({@code org.safere}) modules off the module path, does not add {@code
 * jdk.incubator.vector}, and limits the observable modules so that {@code jdk.jfr} is not resolved:
 * the default options run interpreted, a generating mode is refused with the invalid-argument code,
 * a regex call is refused with the regex functions' diagnostic, and the session profile reports no
 * generated batch.
 *
 * <p>Both launches print the answers of {@link #CHECK_QUERIES} (whole-word arithmetic over every
 * {@code knows} edge, and an internal-ID hash join) after {@code OK}; the build compares the two
 * lines, so the scalar loops without the Vector API agree with the generated stages with it.
 *
 * <p>Arguments: the {@code benchmark-small} fixture directory, the watchdog timeout in seconds, and
 * {@code generated} or {@code interpreted}. Exits 0 on success, {@value #EXIT_MISMATCH} on any
 * failure, and {@value #EXIT_WATCHDOG} when the watchdog halts the JVM.
 */
public final class ModulePathSmoke {

  static final int EXIT_MISMATCH = 1;
  static final int EXIT_WATCHDOG = 3;

  /** A prefix test stays a generated filter region above the scan (see {@code FatJarSmoke}). */
  private static final String FILTER_QUERY =
      "MATCH (p:Person) WHERE p.firstName STARTS WITH 'First001' RETURN p.ID, p.lastName";

  /** The IDs of every Person named {@code First001}, as {@code FatJarSmoke} pins them. */
  private static final List<Long> EXPECTED_IDS =
      List.of(
          1000042L, 1000043L, 1000079L, 1000104L, 1000109L, 1000120L, 1000130L, 1000160L, 1000170L,
          1000182L, 1000189L);

  /** Queries whose one-row answers the two launches must agree on. */
  private static final List<String> CHECK_QUERIES =
      List.of(
          "MATCH (a:Person)-[:knows]->(b:Person) RETURN count(*), sum(a.ID + b.ID * 2),"
              + " sum(a.ID * 1.5 - b.ID)",
          "MATCH (a:Person)-[:knows]->(b:Person)<-[:knows]-(c:Person) WHERE a.ID < c.ID"
              + " RETURN count(*), sum(b.ID - a.ID)");

  private ModulePathSmoke() {}

  public static void main(String[] args) {
    if (args.length != 3 || !(args[2].equals("generated") || args[2].equals("interpreted"))) {
      System.err.println(
          "ModulePathSmoke: usage: <fixture-database> <watchdog-seconds> generated|interpreted");
      System.exit(EXIT_MISMATCH);
    }
    startWatchdog(Long.parseLong(args[1]));
    String answers = "";
    try {
      check(
          ModulePathSmoke.class.getModule().isNamed() == false
              && Database.class.getModule().isNamed(),
          "the engine is not on the module path");
      Path fixture = Path.of(args[0]);
      boolean generated = args[2].equals("generated");
      check(
          ModuleLayer.boot().findModule("io.github.semyonsinchenko.ladybug4j.codegen").isPresent()
              == generated,
          "the codegen module is " + (generated ? "missing" : "resolved"));
      check(
          ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent() == generated,
          "the Vector API module is " + (generated ? "missing" : "resolved"));
      check(
          ModuleLayer.boot().findModule("jdk.jfr").isPresent() == generated,
          "the JFR module is " + (generated ? "missing" : "resolved"));
      check(
          ModuleLayer.boot().findModule("org.safere").isPresent() == generated,
          "the regex module is " + (generated ? "missing" : "resolved"));
      publicApi(fixture, generated ? "ADAPTIVE" : "INTERPRETED");
      if (!generated) {
        try {
          Database.open(fixture, DatabaseOptions.defaults().with("codegen", "ADAPTIVE")).close();
          throw new IllegalStateException("EAGER opened without the codegen module");
        } catch (ClientException refused) {
          check(
              refused.code().equals(ClientErrorCodes.INVALID_ARGUMENT),
              "EAGER without codegen: " + refused.code());
        }
        regexRefused(fixture);
      }
      clientSession(fixture, generated);
      answers = answers(fixture, generated ? "ADAPTIVE" : "INTERPRETED");
    } catch (Throwable failure) {
      System.err.println("ModulePathSmoke: FAILED");
      failure.printStackTrace();
      System.exit(EXIT_MISMATCH);
    }
    System.out.println("ModulePathSmoke: OK " + answers);
    System.exit(0);
  }

  /** Without the regex module a regex call fails while binding, before anything runs. */
  private static void regexRefused(Path fixture) throws Exception {
    try (Database database = Database.open(fixture, DatabaseOptions.defaults());
        Connection connection = database.connect()) {
      connection.prepare("MATCH (p:Person) WHERE p.firstName =~ 'First00.*' RETURN count(*)");
      throw new IllegalStateException("a regex call bound without the regex module");
    } catch (ClientException refused) {
      check(
          refused.code().equals("LBJ-function-regex-functions"),
          "regex without its module: " + refused.code() + " " + refused.getMessage());
    }
  }

  private static void publicApi(Path fixture, String codegen) throws Exception {
    DatabaseOptions options =
        DatabaseOptions.defaults()
            .withMemoryBudgetBytes(1L << 30)
            .withThreads(2)
            .with("codegen", codegen);
    try (BufferAllocator allocator = new RootAllocator();
        Database database = Database.open(fixture, options);
        Connection connection = database.connect();
        QueryResult result = connection.query(FILTER_QUERY);
        ArrowReader reader = ArrowResults.reader(result, allocator)) {
      check(sortedIds(reader).equals(EXPECTED_IDS), "public API rows differ");
    }
  }

  /** The one-row answers of {@link #CHECK_QUERIES}, each row as its values joined by commas. */
  private static String answers(Path fixture, String codegen) throws Exception {
    List<String> rows = new ArrayList<>();
    try (BufferAllocator allocator = new RootAllocator();
        Database database =
            Database.open(fixture, DatabaseOptions.defaults().with("codegen", codegen));
        Connection connection = database.connect()) {
      for (String query : CHECK_QUERIES) {
        try (QueryResult result = connection.query(query);
            ArrowReader reader = ArrowResults.reader(result, allocator)) {
          VectorSchemaRoot root = reader.getVectorSchemaRoot();
          List<String> values = new ArrayList<>();
          while (reader.loadNextBatch()) {
            for (int row = 0; row < root.getRowCount(); row++) {
              for (int column = 0; column < root.getFieldVectors().size(); column++) {
                values.add(String.valueOf(root.getVector(column).getObject(row)));
              }
            }
          }
          check(values.size() == root.getFieldVectors().size(), query + " returned " + values);
          rows.add(String.join(",", values));
        }
      }
    }
    return String.join(";", rows);
  }

  private static void clientSession(Path fixture, boolean generated) throws Exception {
    String mode = generated ? "ADAPTIVE" : ClientSession.defaultCodegenMode();
    try (BufferAllocator consumer = new RootAllocator();
        ClientSession session =
            ClientSession.open(
                fixture.toString(),
                1L << 30,
                2,
                mode,
                new String[0],
                new String[0],
                "",
                0,
                false)) {
      long handle = session.prepare(FILTER_QUERY, 0);
      session.run(handle);
      try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
        session.exportStream(handle, stream.memoryAddress());
        try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
          check(sortedIds(reader).equals(EXPECTED_IDS), "client session rows differ");
        }
      }
      try (ArrowArrayStream profile = ArrowArrayStream.allocateNew(consumer)) {
        session.profile(handle, profile.memoryAddress());
        long batches = generatedBatches(consumer, profile);
        // Adaptive mode runs a query this short interpreted; without the codegen module nothing
        // can run generated.
        check(batches == 0, "the profile reports " + batches + " generated batches");
        check(
            ClientSession.defaultCodegenMode().equals(generated ? "ADAPTIVE" : "INTERPRETED"),
            "the default codegen mode is " + ClientSession.defaultCodegenMode());
      }
      session.closeResult(handle);
    }
    check(ClientSession.liveExportCount() == 0, "an export outlives its release");
  }

  private static List<Long> sortedIds(ArrowReader reader) throws Exception {
    List<Long> ids = new ArrayList<>();
    VectorSchemaRoot root = reader.getVectorSchemaRoot();
    while (reader.loadNextBatch()) {
      BigIntVector column = (BigIntVector) root.getVector(0);
      for (int i = 0; i < root.getRowCount(); i++) {
        ids.add(column.get(i));
      }
    }
    ids.sort(null);
    return ids;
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

  private static void startWatchdog(long seconds) {
    Thread watchdog =
        new Thread(
            () -> {
              try {
                Thread.sleep(seconds * 1000);
              } catch (InterruptedException interrupted) {
                return;
              }
              System.err.println(
                  "ModulePathSmoke: watchdog halted the JVM after " + seconds + " s");
              Runtime.getRuntime().halt(EXIT_WATCHDOG);
            },
            "module-path-smoke-watchdog");
    watchdog.setDaemon(true);
    watchdog.start();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new IllegalStateException(message);
    }
  }
}
