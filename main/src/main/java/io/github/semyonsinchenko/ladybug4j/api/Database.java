package io.github.semyonsinchenko.ladybug4j.api;

import io.github.semyonsinchenko.ladybug4j.main.StartupValidator;
import io.github.semyonsinchenko.ladybug4j.main.client.ClientErrors;
import io.github.semyonsinchenko.ladybug4j.main.client.OpenOptions;
import java.nio.file.Path;
import java.util.Objects;

/**
 * A Ladybug database opened read-only. Open one per directory and share it between threads; each
 * thread queries through its own {@link Connection}.
 *
 * <pre>{@code
 * try (Database database = Database.open(Path.of("my-db"));
 *     Connection connection = database.connect();
 *     QueryResult result = connection.query("MATCH (p:Person) RETURN p.name");
 *     Arena arena = Arena.ofConfined()) {
 *   MemorySegment stream = arena.allocate(40);
 *   result.exportArrowStream(stream);
 *   // hand the stream to an Arrow C stream consumer, which releases it
 * }
 * }</pre>
 *
 * <p>With Arrow Java on the class path, the {@code ladybug4j-arrow} module's {@code
 * ArrowResults.reader(result, allocator)} returns an {@code ArrowReader} instead.
 *
 * <p>Every method throws only {@link ClientException}.
 */
public final class Database implements AutoCloseable {

  private final io.github.semyonsinchenko.ladybug4j.main.Database engine;

  private Database(io.github.semyonsinchenko.ladybug4j.main.Database engine) {
    this.engine = engine;
  }

  /** Opens the database in directory {@code path} with the default options. */
  public static Database open(Path path) {
    return open(path, DatabaseOptions.defaults());
  }

  /**
   * Opens the database in directory {@code path} with {@code options}. Nothing stays open when it
   * fails.
   *
   * @throws ClientException {@link ClientErrorCodes#STARTUP} when the JVM lacks a required option
   *     or runs an unsupported Java version or platform; {@link ClientErrorCodes#INVALID_ARGUMENT}
   *     for a null argument or an option value the engine refuses; {@link ClientErrorCodes#OPEN}
   *     for a database with unfinished writes or an unsupported or malformed file
   */
  public static Database open(Path path, DatabaseOptions options) {
    if (path == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "path or options is null");
    }
    return open(path.toString(), options);
  }

  /**
   * Opens the database at {@code location} with {@code options}: a local path, or a location such
   * as {@code s3://bucket/my-db} read through a byte source added with {@link
   * DatabaseOptions#withByteSource}. Nothing stays open when it fails.
   *
   * @throws ClientException as {@link #open(Path, DatabaseOptions)}, and {@link
   *     ClientErrorCodes#INVALID_ARGUMENT} for a location whose scheme no byte source serves
   */
  public static Database open(String location, DatabaseOptions options) {
    if (location == null || options == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "location or options is null");
    }
    try {
      StartupValidator.validate();
    } catch (StartupValidator.StartupFailure failure) {
      throw new ClientException(ClientErrorCodes.STARTUP, failure.getMessage());
    }
    return new Database(OpenOptions.open(location, options.engineOptions()));
  }

  /** A new connection; close it when done. */
  public Connection connect() {
    try {
      return new Connection(engine, engine.connect());
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /**
   * The query admission counters: the {@code max_running_queries} limit ({@code 0} for none), the
   * executions producing now and waiting for a slot, and the executions admitted, rejected because
   * the queue was full, and timed out since open.
   */
  public static final class AdmissionStatus {
    private final int limit;
    private final int running;
    private final int queued;
    private final long admitted;
    private final long rejected;
    private final long timedOut;

    AdmissionStatus(
        int limit, int running, int queued, long admitted, long rejected, long timedOut) {
      this.limit = limit;
      this.running = running;
      this.queued = queued;
      this.admitted = admitted;
      this.rejected = rejected;
      this.timedOut = timedOut;
    }

    /** The {@code max_running_queries} limit, {@code 0} for none. */
    public int limit() {
      return limit;
    }

    /** The executions producing now. */
    public int running() {
      return running;
    }

    /** The executions waiting for a slot now. */
    public int queued() {
      return queued;
    }

    /** The executions admitted since open. */
    public long admitted() {
      return admitted;
    }

    /** The executions rejected because the queue was full, since open. */
    public long rejected() {
      return rejected;
    }

    /** The executions that timed out waiting for a slot, since open. */
    public long timedOut() {
      return timedOut;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof AdmissionStatus that
          && limit == that.limit
          && running == that.running
          && queued == that.queued
          && admitted == that.admitted
          && rejected == that.rejected
          && timedOut == that.timedOut;
    }

    @Override
    public int hashCode() {
      return Objects.hash(limit, running, queued, admitted, rejected, timedOut);
    }

    @Override
    public String toString() {
      return "AdmissionStatus[limit="
          + limit
          + ", running="
          + running
          + ", queued="
          + queued
          + ", admitted="
          + admitted
          + ", rejected="
          + rejected
          + ", timedOut="
          + timedOut
          + "]";
    }
  }

  /** The database's query admission counters now; never waits. */
  public AdmissionStatus admissionStatus() {
    try {
      var status = engine.admissionStatus();
      return new AdmissionStatus(
          status.limit(),
          status.running(),
          status.queued(),
          status.admitted(),
          status.rejected(),
          status.timedOut());
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /** Closes the database; results already read stay valid until closed. Idempotent. */
  @Override
  public void close() {
    try {
      engine.close();
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }
}
