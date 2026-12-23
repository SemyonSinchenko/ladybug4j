package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.spill.InvalidSpillOptionsException;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillOptions;
import io.github.semyonsinchenko.ladybug4j.common.types.TimeZones;
import io.github.semyonsinchenko.ladybug4j.function.ListConstant;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryParameters;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.parser.Completions;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import java.math.BigInteger;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;

/**
 * The single facade for foreign in-process callers such as the Python package and its TUI. Its
 * methods take primitives, strings, and addresses of consumer-allocated Arrow C stream structs, and
 * return opaque handles or nothing; results and session tables leave only as Arrow streams. Every
 * failure is a {@link ClientException}, except a JVM {@link VirtualMachineError}, which propagates
 * unchanged.
 *
 * <p>Native counterpart: {@code src/include/c_api} plays the same role for native callers.
 *
 * <p>Handles: a handle is an opaque non-zero {@code long}, {@code (sessionId << 40) | sequence},
 * where the session ID is unique in the process and the sequence is never reused within the
 * session, so a closed handle can never be confused with a later one. Every handle-taking call
 * distinguishes a never-issued, a foreign, and a closed handle with its own code.
 *
 * <p>Threading: every method is thread-safe. {@link #run} executes on the calling thread, bounded
 * by the database's query timeout; {@link #cancel} works from any thread, before or during the run,
 * and never waits. Handle states change only by compare-and-set, so no lock is held across an
 * execution. Every wait is bounded by the database's join timeout.
 *
 * <p>Lifetime: a session from {@link #open} owns its database and closes it last; a session from
 * {@link #over} borrows it. Each handle owns one {@link Connection} and its prepared plan until its
 * production ended, and, after a run, one forward-only {@link QueryResult} stream whose untaken
 * batches are held in {@code CLIENT_RESULTS} until the handle closes, or, once exported, until the
 * consumer released the stream and every array, which may be after the handle, the session, and the
 * database closed. Closing the session cancels every unfinished stream, exported ones included, and
 * closes every handle.
 *
 * <p>Arrow export: the consumer allocates only the {@code ArrowArrayStream} base struct; every
 * schema, array, buffer, and private block it receives is allocated by Ladybug4j and freed only by
 * its release callback. No address is kept after the call returns.
 */
public final class ClientSession implements AutoCloseable {

  private static final int SEQUENCE_BITS = 40;
  private static final long SEQUENCE_MASK = (1L << SEQUENCE_BITS) - 1;
  private static final long MAX_SESSION_ID = (1L << 23) - 1;

  /**
   * The only static state besides the embedded logging configuration: a process-wide identity
   * counter, so that a handle of one session never resolves in another. It carries no data and no
   * ownership.
   */
  private static final AtomicLong SESSION_IDS = new AtomicLong();

  private final long sessionId;
  private final Database database;
  private final boolean ownsDatabase;
  private final AtomicLong sequences = new AtomicLong();
  private final ConcurrentHashMap<Long, Entry> entries = new ConcurrentHashMap<>();

  /** Parameter sets not yet consumed; their handles share the result handles' sequence. */
  private final ConcurrentHashMap<Long, ParameterSet> parameterSets = new ConcurrentHashMap<>();

  private final AtomicBoolean closing = new AtomicBoolean();
  private volatile boolean closed;

  /** Points of {@link #prepare} at which a test in this package can hold the preparing thread. */
  enum PrepareStep {
    /** Before the connection opens and the query is planned. */
    PLANNING,
    /** After the new handle entered the table, before the session's closed flag is read. */
    REGISTERED
  }

  // A test seam for this package; null otherwise.
  private volatile Consumer<PrepareStep> prepareHook;

  private ClientSession(long sessionId, Database database, boolean ownsDatabase) {
    this.sessionId = sessionId;
    this.database = database;
    this.ownsDatabase = ownsDatabase;
  }

  /**
   * The name of the engine's default codegen mode, one of the mode names {@link #open} accepts, so
   * a client without an explicit mode follows the engine default.
   */
  public static String defaultCodegenMode() {
    return CodegenOptions.defaults().mode().name();
  }

  /**
   * Opens the database at {@code databasePath} read-only with the given engine options and the
   * defaults for every other option; the session owns it. Every argument is checked before any
   * database file is opened.
   *
   * @param memoryBudgetBytes the database memory budget; at least {@link
   *     Limits#MIN_MEMORY_BUDGET_BYTES}
   * @param maxThreads the worker count; {@code 0} for the engine default, the available processors
   * @param codegenMode exactly one of {@code INTERPRETED}, {@code EAGER}, {@code TIERED}, {@code
   *     ADAPTIVE}, and {@code VERIFY}, which is eager compilation with every batch verified against
   *     the scalar evaluators; case-sensitive
   * @param optimizerRules the names of built-in optimizer rules to switch on, each one of {@link
   *     #optInOptimizerRules()}; empty for none
   * @param disabledOptimizerRules the names of built-in optimizer rules to switch off, each one of
   *     {@link #optInOptimizerRules()} and none of {@code optimizerRules}; empty for none, which
   *     keeps the rules of {@link #defaultOptimizerRules()} on
   * @param spillDirectory the spill directory; empty for spilling off
   * @param maxSpillBytes the spill quota in bytes; 0 for no quota; requires a spill directory
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null or invalid path, a
   *     budget below the minimum, a negative worker count, another mode name, a null, unknown or
   *     repeated rule name, a rule both switched on and off, a spill directory that is a file or
   *     cannot be created, a negative quota, or a quota without a directory; {@link
   *     ClientErrorCodes#OPEN} for a pending WAL or shadow artifact or an unsupported or malformed
   *     file. Nothing stays open
   */
  public static ClientSession open(
      String databasePath,
      long memoryBudgetBytes,
      int maxThreads,
      String codegenMode,
      String[] optimizerRules,
      String[] disabledOptimizerRules,
      String spillDirectory,
      long maxSpillBytes) {
    if (databasePath == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "database path is null");
    }
    Path path;
    try {
      path = Path.of(databasePath);
    } catch (InvalidPathException invalid) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalid.getMessage());
    }
    DatabaseOptions options =
        openOptions(
                memoryBudgetBytes, maxThreads, codegenMode, optimizerRules, disabledOptimizerRules)
            .withSpill(spillOptions(spillDirectory, maxSpillBytes));
    Database database;
    try {
      database = Database.open(path, options);
    } catch (InvalidSpillOptionsException invalidSpill) {
      // The spill directory is checked before any database file is opened.
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalidSpill.getMessage());
    } catch (Throwable failure) {
      throw ClientErrors.mapOpen(failure);
    }
    try {
      return new ClientSession(nextSessionId(), database, true);
    } catch (Throwable failure) {
      try {
        database.close();
      } catch (RuntimeException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw ClientErrors.map(failure);
    }
  }

  /** The spill options of {@link #open}, checked before anything is opened. */
  private static SpillOptions spillOptions(String spillDirectory, long maxSpillBytes) {
    if (spillDirectory == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "spill directory is null");
    }
    try {
      return new SpillOptions(
          spillDirectory.isEmpty() ? null : Path.of(spillDirectory), maxSpillBytes);
    } catch (IllegalArgumentException invalid) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalid.getMessage());
    }
  }

  /** The default database options with the checked engine options of {@link #open}. */
  private static DatabaseOptions openOptions(
      long memoryBudgetBytes,
      int maxThreads,
      String codegenMode,
      String[] optimizerRules,
      String[] disabledOptimizerRules) {
    if (memoryBudgetBytes < Limits.MIN_MEMORY_BUDGET_BYTES) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "memory budget "
              + memoryBudgetBytes
              + " bytes is below the minimum of "
              + Limits.MIN_MEMORY_BUDGET_BYTES
              + " bytes");
    }
    if (maxThreads < 0) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "worker count " + maxThreads + " is negative; 0 selects the default");
    }
    CodegenOptions codegen =
        switch (OpenMode.named(codegenMode)) {
          case INTERPRETED -> CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED);
          case EAGER -> CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER);
          case TIERED -> CodegenOptions.defaults().withMode(CodegenOptions.Mode.TIERED);
          case ADAPTIVE -> CodegenOptions.defaults().withMode(CodegenOptions.Mode.ADAPTIVE);
          case VERIFY ->
              CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER).withVerify(true);
        };
    ExecutionOptions execution =
        maxThreads == 0 ? ExecutionOptions.defaults() : ExecutionOptions.withThreads(maxThreads);
    return DatabaseOptions.defaults()
        .withMemoryBudgetBytes(memoryBudgetBytes)
        .withExecution(execution)
        .withCodegen(codegen)
        .withOptimizerRules(optimizerRules(optimizerRules, disabledOptimizerRules));
  }

  /**
   * The names of the built-in optimizer rules a client may switch on or off with {@link #open}, in
   * registry order.
   */
  public static String[] optInOptimizerRules() {
    return OptimizerRules.builtInOptInNames().toArray(String[]::new);
  }

  /** The names of the built-in optimizer rules on unless switched off, in registry order. */
  public static String[] defaultOptimizerRules() {
    return OptimizerRules.builtInOnByDefaultNames().toArray(String[]::new);
  }

  /**
   * The rules {@code names} on and {@code disabled} off, checked here so a bad name opens nothing.
   */
  private static OptimizerRules optimizerRules(String[] names, String[] disabled) {
    if (names == null
        || Arrays.asList(names).contains(null)
        || disabled == null
        || Arrays.asList(disabled).contains(null)) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT, "optimizer rules are null or hold a null name");
    }
    OptimizerRules rules = OptimizerRules.of(List.of(names), List.of(disabled), List.of());
    try {
      rules.sequence();
    } catch (IllegalArgumentException invalid) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalid.getMessage());
    }
    return rules;
  }

  /** The code generation modes a client opens with; names are exact and case-sensitive. */
  private enum OpenMode {
    INTERPRETED,
    EAGER,
    TIERED,
    ADAPTIVE,
    VERIFY;

    static OpenMode named(String name) {
      for (OpenMode mode : values()) {
        if (mode.name().equals(name)) {
          return mode;
        }
      }
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "codegen mode "
              + (name == null ? "null" : "'" + name + "'")
              + " is not one of INTERPRETED, EAGER, TIERED, ADAPTIVE, VERIFY");
    }
  }

  /** A session over the open {@code database}, which it borrows and never closes. */
  public static ClientSession over(Database database) {
    if (database == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "database is null");
    }
    return new ClientSession(nextSessionId(), database, false);
  }

  private static long nextSessionId() {
    long id = SESSION_IDS.incrementAndGet();
    if (id > MAX_SESSION_ID) {
      throw new ClientException(
          ClientErrorCodes.INTERNAL, "client session identifiers are exhausted");
    }
    return id;
  }

  /**
   * Checks a time zone name for {@link #prepare(String, long, String)}.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null or invalid zone
   */
  public void validateTimeZone(String zone) {
    requireOpen();
    if (zone == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "time zone is null");
    }
    try {
      TimeZones.resolve(zone);
    } catch (DateTimeException invalid) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "Invalid time zone: " + zone);
    }
  }

  /** A connection under {@code zone}: one session serves several client connections. */
  private Connection connect(String zone) {
    validateTimeZone(zone);
    Connection connection = database.connect();
    connection.setTimeZone(zone);
    return connection;
  }

  /**
   * Creates an empty parameter set and returns its handle. A set lives until a {@link #prepare}
   * consumes it, {@link #closeParameters} closes it, or the session closes.
   */
  public long createParameters() {
    requireOpen();
    ParameterSet set = new ParameterSet(nextHandle());
    parameterSets.put(set.handle, set);
    // Pairs with close(), as in prepare: at least one side drops the set.
    if (closed) {
      parameterSets.remove(set.handle);
      throw sessionClosed();
    }
    return set.handle;
  }

  /** Sets {@code name} to an untyped null in {@code parameters}, replacing any value. */
  public void setNullParameter(long parameters, String name) {
    resolveParameters(parameters).set(name, values -> values.withNull(name));
  }

  /** Sets {@code name} to a {@code BOOL} in {@code parameters}, replacing any value. */
  public void setBoolParameter(long parameters, String name, boolean value) {
    resolveParameters(parameters).set(name, values -> values.withBool(name, value));
  }

  /** Sets {@code name} to an {@code INT64} in {@code parameters}, replacing any value. */
  public void setInt64Parameter(long parameters, String name, long value) {
    resolveParameters(parameters).set(name, values -> values.withInt64(name, value));
  }

  /**
   * Sets {@code name} to an {@code INT32} in {@code parameters}, replacing any value.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a value outside the
   *     {@code INT32} range; the set is unchanged
   */
  public void setInt32Parameter(long parameters, String name, long value) {
    resolveParameters(parameters).set(name, values -> values.withInt32(name, value));
  }

  /**
   * Sets {@code name} to an {@code INT16} in {@code parameters}, replacing any value.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a value outside the
   *     {@code INT16} range; the set is unchanged
   */
  public void setInt16Parameter(long parameters, String name, long value) {
    resolveParameters(parameters).set(name, values -> values.withInt16(name, value));
  }

  /**
   * Sets {@code name} to an {@code INT8} in {@code parameters}, replacing any value.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a value outside the
   *     {@code INT8} range; the set is unchanged
   */
  public void setInt8Parameter(long parameters, String name, long value) {
    resolveParameters(parameters).set(name, values -> values.withInt8(name, value));
  }

  /**
   * Sets {@code name} to an {@code UINT32} in {@code parameters}, replacing any value.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a value outside the
   *     {@code UINT32} range; the set is unchanged
   */
  public void setUInt32Parameter(long parameters, String name, long value) {
    resolveParameters(parameters).set(name, values -> values.withUInt32(name, value));
  }

  /**
   * Sets {@code name} to an {@code UINT16} in {@code parameters}, replacing any value.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a value outside the
   *     {@code UINT16} range; the set is unchanged
   */
  public void setUInt16Parameter(long parameters, String name, long value) {
    resolveParameters(parameters).set(name, values -> values.withUInt16(name, value));
  }

  /**
   * Sets {@code name} to an {@code UINT8} in {@code parameters}, replacing any value.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a value outside the
   *     {@code UINT8} range; the set is unchanged
   */
  public void setUInt8Parameter(long parameters, String name, long value) {
    resolveParameters(parameters).set(name, values -> values.withUInt8(name, value));
  }

  /**
   * Sets {@code name} to a {@code UINT64} given as its 64 bits in {@code parameters}, replacing any
   * value: {@code -1} is 2^64 − 1.
   */
  public void setUInt64Parameter(long parameters, String name, long bits) {
    resolveParameters(parameters).set(name, values -> values.withUInt64(name, bits));
  }

  /**
   * Sets {@code name} to the {@code UUID} whose canonical 128-bit value is {@code high·2^64 +
   * unsigned(low)} in {@code parameters}, replacing any value.
   */
  public void setUuidParameter(long parameters, String name, long low, long high) {
    resolveParameters(parameters)
        .set(name, values -> values.withUuid(name, new java.util.UUID(high, low)));
  }

  /**
   * Sets {@code name} to a {@code BLOB} of {@code value}'s bytes in {@code parameters}, replacing
   * any value.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null value; the set is
   *     unchanged
   */
  public void setBlobParameter(long parameters, String name, byte[] value) {
    ParameterSet set = resolveParameters(parameters);
    if (value == null) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT, "the value of parameter " + name + " is null");
    }
    set.set(name, values -> values.withBlob(name, value));
  }

  /**
   * Sets {@code name} to a list in {@code parameters}, replacing any value. The list is given as
   * nodes in pre-order, the encoding {@link ListConstant#fromNodes} documents: a kind per node
   * ({@code 0} null, {@code 1} {@code BOOL}, {@code 2} {@code INT64}, {@code 3} {@code DOUBLE},
   * {@code 4} {@code STRING}, {@code 5} list), a list node's element count, the integer or floating
   * value, and each node's running end in the UTF-8 bytes of the strings. The element type follows
   * native's typing of a list parameter.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null array, a malformed
   *     encoding, invalid UTF-8, or elements native cannot join (with native's message); the set is
   *     unchanged
   */
  public void setListParameter(
      long parameters,
      String name,
      byte[] kinds,
      int[] sizes,
      long[] longs,
      double[] doubles,
      byte[] utf8,
      int[] utf8Ends) {
    ParameterSet set = resolveParameters(parameters);
    if (kinds == null
        || sizes == null
        || longs == null
        || doubles == null
        || utf8 == null
        || utf8Ends == null) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT, "the value of parameter " + name + " is null");
    }
    set.set(
        name,
        values ->
            values.withList(
                name, ListConstant.fromNodes(kinds, sizes, longs, doubles, utf8, utf8Ends)));
  }

  /**
   * Sets {@code name} to the {@code INT128} {@code high·2^64 + unsigned(low)} in {@code
   * parameters}, replacing any value.
   */
  public void setInt128Parameter(long parameters, String name, long low, long high) {
    resolveParameters(parameters).set(name, values -> values.withInt128(name, words(low, high)));
  }

  /**
   * Sets {@code name} to the {@code DECIMAL(precision, scale)} whose scaled integer is the two's
   * complement {@code high·2^64 + unsigned(low)} in {@code parameters}, replacing any value: {@code
   * -123.45} as {@code DECIMAL(5, 2)} is the words of {@code -12345}.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a precision outside 1 to
   *     38, a scale outside 0 to the precision, or a scaled integer whose magnitude reaches {@code
   *     10^precision}; the set is unchanged
   */
  public void setDecimalParameter(
      long parameters, String name, long low, long high, int precision, int scale) {
    resolveParameters(parameters)
        .set(name, values -> values.withDecimal(name, words(low, high), precision, scale));
  }

  /** The two's complement 128-bit integer of the words {@code low} and {@code high}. */
  private static BigInteger words(long low, long high) {
    return BigInteger.valueOf(high)
        .shiftLeft(64)
        .or(BigInteger.valueOf(low).and(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)));
  }

  /**
   * Sets {@code name} to a {@code DOUBLE} in {@code parameters}, replacing any value; NaN and
   * infinities keep their bits.
   */
  public void setDoubleParameter(long parameters, String name, double value) {
    resolveParameters(parameters).set(name, values -> values.withDouble(name, value));
  }

  /**
   * Sets {@code name} to a {@code FLOAT} in {@code parameters}, replacing any value; NaN and
   * infinities keep their bits.
   */
  public void setFloatParameter(long parameters, String name, float value) {
    resolveParameters(parameters).set(name, values -> values.withFloat(name, value));
  }

  /**
   * Sets {@code name} to a {@code DATE} of {@code days} since 1970-01-01 in {@code parameters},
   * replacing any value.
   */
  public void setDateParameter(long parameters, String name, int days) {
    resolveParameters(parameters)
        .set(name, values -> values.withDate(name, LocalDate.ofEpochDay(days)));
  }

  /**
   * Sets {@code name} to a value of the timestamp type {@code typeName} in {@code parameters},
   * replacing any value: {@code value} is the count since 1970-01-01 00:00:00 (UTC for {@code
   * TIMESTAMP_TZ}) in the type's unit, microseconds for {@code TIMESTAMP} and {@code TIMESTAMP_TZ},
   * seconds, milliseconds or nanoseconds for {@code TIMESTAMP_SEC}, {@code TIMESTAMP_MS} and {@code
   * TIMESTAMP_NS}.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a type name that is not
   *     one of those five, such as {@code DATE} or {@code TIMESTAMPTZ}; the set is unchanged
   */
  public void setTimestampParameter(long parameters, String name, String typeName, long value) {
    ParameterSet set = resolveParameters(parameters);
    LogicalTypeId type = timestampType(typeName);
    if (type == null) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "the type of parameter " + name + " is " + typeName + ", which is not a timestamp type");
    }
    set.set(name, values -> values.withTimestamp(name, type, value));
  }

  /** Sets {@code name} to an {@code INTERVAL} in {@code parameters}, replacing any value. */
  public void setIntervalParameter(
      long parameters, String name, int months, int days, long micros) {
    ParameterSet set = resolveParameters(parameters);
    set.set(name, values -> values.withInterval(name, months, days, micros));
  }

  private static LogicalTypeId timestampType(String typeName) {
    if (typeName == null) {
      return null;
    }
    for (LogicalTypeId type : LogicalTypeId.values()) {
      if (type.name().equals(typeName) && TimestampText.isTimestamp(type)) {
        return type;
      }
    }
    return null;
  }

  /**
   * Sets {@code name} to a {@code STRING} in {@code parameters}, replacing any value.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null value or one that
   *     is not valid UTF-16; the set is unchanged
   */
  public void setStringParameter(long parameters, String name, String value) {
    ParameterSet set = resolveParameters(parameters);
    if (value == null) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT, "the value of parameter " + name + " is null");
    }
    set.set(name, values -> values.withString(name, value));
  }

  /** Closes the parameter set {@code parameters}, which no prepare consumed. */
  public void closeParameters(long parameters) {
    ParameterSet set = resolveParameters(parameters);
    parameterSets.remove(set.handle, set);
  }

  /**
   * Parses, binds, plans, optimizes, maps, and lowers {@code query} with the values of the
   * parameter set {@code parameters} on the calling thread and returns a handle in the prepared
   * state; nothing runs until {@link #run}. A failed preparation creates no handle.
   *
   * @param parameters a parameter set handle, or zero for no values; a set is removed from the
   *     session before anything else happens, so it is consumed whether preparation succeeds or
   *     fails
   */
  public long prepare(String query, long parameters) {
    return prepare(query, parameters, "UTC");
  }

  /** {@link #prepare(String, long)} under the session time zone {@code zone}. */
  public long prepare(String query, long parameters, String zone) {
    requireOpen();
    QueryParameters values = QueryParameters.empty();
    if (parameters != 0) {
      ParameterSet set = resolveParameters(parameters);
      if (!parameterSets.remove(set.handle, set)) {
        throw stale(parameters);
      }
      values = set.values();
    }
    if (query == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "query is null");
    }
    Connection connection = null;
    try {
      prepareStep(PrepareStep.PLANNING);
      connection = connect(zone);
      PreparedStatement statement = connection.prepare(query, values);
      Entry entry = new Entry(nextHandle(), connection, statement);
      entries.put(entry.handle, entry);
      prepareStep(PrepareStep.REGISTERED);
      // Pairs with close(): it writes closed and then reads the table, while this writes the table
      // and then reads closed, so at least one side closes the entry.
      if (closed) {
        closeEntry(entry, deadline(), false);
        throw sessionClosed();
      }
      return entry.handle;
    } catch (Throwable failure) {
      if (connection != null) {
        connection.close();
      }
      // A close during the prepare may close an owned database under it; that failure is the close.
      if (closed && !(failure instanceof VirtualMachineError)) {
        throw sessionClosed();
      }
      throw ClientErrors.map(failure);
    }
  }

  /** Runs {@code hook} on the preparing thread at each {@link PrepareStep}; for tests. */
  void onPrepareStep(Consumer<PrepareStep> hook) {
    prepareHook = hook;
  }

  private void prepareStep(PrepareStep step) {
    Consumer<PrepareStep> hook = prepareHook;
    if (hook != null) {
      hook.accept(step);
    }
  }

  /** The next handle of this session's one sequence. */
  private long nextHandle() {
    long sequence = sequences.incrementAndGet();
    if (sequence > SEQUENCE_MASK) {
      throw new ClientException(
          ClientErrorCodes.INTERNAL, "client handle sequence of session is exhausted");
    }
    return (sessionId << SEQUENCE_BITS) | sequence;
  }

  /**
   * Executes the prepared query of {@code resultHandle}: every pipeline its root depends on runs on
   * the calling thread, and the call returns once the first result batch is ready, the stream
   * ended, or the execution failed, bounded by the database's query timeout. The handle is then
   * streaming. A handle runs at most once.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_STATE} for a handle that ran or is
   *     running; the cancellation diagnostic {@link QueryExecutionException#CANCELLED} when the
   *     handle was cancelled or closed before or during the run; the execution's stable diagnostic
   *     when the run failed, leaving the handle failed and holding no result bytes
   */
  public void run(long resultHandle) {
    run(resultHandle, false);
  }

  /**
   * {@link #run(long)}; with {@code profile} the execution also records every operator's time for
   * {@link #profile}, as native does under {@code PROFILE}.
   */
  public void run(long resultHandle, boolean profile) {
    Entry entry = resolve(resultHandle);
    if (!entry.state.compareAndSet(State.PREPARED, State.RUNNING)) {
      State state = entry.state.get();
      throw switch (state) {
        case CANCELLED -> cancelled(resultHandle);
        case CLOSED -> stale(resultHandle);
        case PREPARED, RUNNING, STREAMING, FAILED, EXPORTED ->
            new ClientException(
                ClientErrorCodes.INVALID_STATE,
                "handle " + resultHandle + " is " + state + " and cannot run");
      };
    }
    try {
      runClaimed(entry, profile);
    } finally {
      entry.finished.countDown();
    }
  }

  /** {@link #run} after this thread moved the entry from prepared to running. */
  private void runClaimed(Entry entry, boolean profile) {
    QueryResult result;
    try {
      result = entry.connection.execute(entry.statement, QueryParameters.empty(), profile);
    } catch (Throwable failure) {
      // A cancel closes the connection, so any failure after a cancel request is the cancellation.
      boolean cancelRequested = entry.cancelRequested;
      entry.state.compareAndSet(State.RUNNING, cancelRequested ? State.CANCELLED : State.FAILED);
      entry.dropExecution();
      if (failure instanceof VirtualMachineError error) {
        throw error;
      }
      throw cancelRequested ? cancelled(entry.handle) : ClientErrors.map(failure);
    }
    entry.result = result;
    if (!entry.state.compareAndSet(State.RUNNING, State.STREAMING)) {
      // The handle closed during the run; the closer saw RUNNING, so the result is released here.
      closeQuietly(result);
      throw cancelled(entry.handle);
    }
    // A cancel that saw RUNNING writes cancelRequested; this wrote STREAMING and now reads it. So
    // the run either sees that cancel and honors it, or had already started streaming before the
    // cancel took effect. A cancel that saw STREAMING cancels the stream itself.
    if (entry.cancelRequested && entry.state.compareAndSet(State.STREAMING, State.CANCELLED)) {
      closeQuietly(result);
      throw cancelled(entry.handle);
    }
    result.whenProductionEnded(() -> entry.productionEnded(result));
  }

  private static void closeQuietly(QueryResult result) {
    try {
      result.close();
    } catch (RuntimeException closeFailure) {
      // The result releases its state itself when its production ends.
    }
  }

  /**
   * Requests cancellation of {@code resultHandle} from any thread without waiting. A prepared
   * handle becomes cancelled and its run fails with the cancellation diagnostic; a running one
   * stops, including an execution that has not yet started its operators; a streaming one whose
   * stream has not ended becomes cancelled; an exported one makes every later batch request of its
   * stream fail with the cancellation diagnostic, while batches already handed out stay valid. A
   * handle whose stream ended, and a failed or cancelled one, is left as is.
   */
  public void cancel(long resultHandle) {
    Entry entry = resolve(resultHandle);
    while (true) {
      State state = entry.state.get();
      switch (state) {
        case PREPARED -> {
          entry.cancelRequested = true;
          if (entry.state.compareAndSet(State.PREPARED, State.CANCELLED)) {
            return;
          }
        }
        case RUNNING -> {
          // Written before the connection closes, so the run maps the failure it causes. The run
          // writes STREAMING and then reads the request; this wrote the request and reads the
          // state again, so a run that missed the request is cancelled as a stream here.
          entry.cancelRequested = true;
          Connection connection = entry.connection;
          if (connection != null) {
            connection.close();
          }
          if (entry.state.get() == State.RUNNING) {
            return;
          }
        }
        case STREAMING -> {
          QueryResult result = entry.result;
          result.cancel();
          if (result.productionSucceeded()
              || entry.state.compareAndSet(State.STREAMING, State.CANCELLED)) {
            return;
          }
        }
        case EXPORTED -> {
          entry.result.cancel();
          return;
        }
        case FAILED, CANCELLED, CLOSED -> {
          return;
        }
      }
    }
  }

  /**
   * Closes {@code resultHandle}: cancels a running or streaming execution and waits for it to stop
   * within the join timeout, releases its untaken batches exactly once, and removes the handle. An
   * exported handle is only removed: its stream keeps yielding batches until it ends or is
   * released.
   *
   * @throws ClientException {@link ClientErrorCodes#TIMEOUT} if the run did not stop in time; the
   *     handle is still removed, and the run releases its result itself when it ends
   */
  public void closeResult(long resultHandle) {
    closeEntry(resolve(resultHandle), deadline(), false);
  }

  /**
   * Exports the result stream of the streaming {@code resultHandle} into the consumer-allocated
   * {@code ArrowArrayStream} at {@code arrowArrayStreamAddress} and moves the handle to the
   * exported state; a handle is exported at most once. Each {@code get_next} takes the next batch
   * from the running query. From then on the export owns the result: closing the handle leaves the
   * stream running, closing the session cancels it, and the result's bytes return to {@code
   * CLIENT_RESULTS} when the stream and its last array are released, on whichever thread.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for address zero; {@link
   *     ClientErrorCodes#INVALID_STATE} for a handle that is not streaming or was exported; {@code
   *     LBJ-main-arrow-jni-load} if the Arrow C Data JNI library cannot be loaded. On every failure
   *     the address is untouched and the handle is unchanged
   */
  public void exportStream(long resultHandle, long arrowArrayStreamAddress) {
    requireOpen();
    requireAddress(arrowArrayStreamAddress);
    Entry entry = resolve(resultHandle);
    State state = entry.state.get();
    if (state != State.STREAMING) {
      throw new ClientException(
          ClientErrorCodes.INVALID_STATE,
          "handle " + resultHandle + " is " + state + " and cannot be exported");
    }
    if (!entry.state.compareAndSet(State.STREAMING, State.EXPORTED)) {
      State now = entry.state.get();
      throw now == State.CLOSED
          ? stale(resultHandle)
          : new ClientException(
              ClientErrorCodes.INVALID_STATE,
              "handle " + resultHandle + " is " + now + " and cannot be exported");
    }
    QueryResult result = entry.result;
    try {
      ArrowExport.exportStream(result, database, arrowArrayStreamAddress);
    } catch (Throwable failure) {
      // A close that saw EXPORTED left the result to the export, so it is released here.
      if (!entry.state.compareAndSet(State.EXPORTED, State.STREAMING)) {
        result.detach();
        if (!(failure instanceof VirtualMachineError)) {
          throw stale(resultHandle);
        }
      }
      throw ClientErrors.map(failure);
    }
  }

  /** Exports {@code table} as an owned stream, as {@link #exportStream} exports a result. */
  private void exportTable(ClientTable table, String name, long arrowArrayStreamAddress) {
    MemoryManager memory = database.memory();
    ResultStreamReader reader = TableExport.stream(table, name, memory);
    try {
      Data.exportArrayStream(
          ArrowExport.allocator(), reader, ArrowArrayStream.wrap(arrowArrayStreamAddress));
    } catch (Throwable failure) {
      ArrowExport.abandon(reader);
      throw failure;
    }
    reader.export().holder().governor().holder().markLiveExport();
    reader.export().commit();
  }

  /**
   * The live exported streams and arrays of the whole process: every stream from its export until
   * its release, and every array from its {@code get_next} until its release, of every session and
   * database, including closed ones. A launcher refuses to shut the JVM down while it is non-zero.
   * Needs no session, never blocks, and never fails.
   */
  public static long liveExportCount() {
    return ArrowExport.liveExportCount();
  }

  /**
   * Prepares an embedding JVM, such as the one the Python package starts, before its first session:
   * runs the engine's startup validation, sends every {@code java.util.logging} record of the
   * engine and of bundled libraries at {@code level} or above to {@code ladybug4j.log} in {@code
   * logDirectory}, and redirects {@link System#out} and {@link System#err} to {@code
   * java-stdout.log} and {@code java-stderr.log} there. The directory is created if missing.
   *
   * <p>The configuration holds for the life of the process: a repeated call with equal arguments
   * does nothing, and any other repeated call fails, leaving the first configuration in effect.
   *
   * @param level one of {@code DEBUG}, {@code INFO}, {@code WARNING}, {@code ERROR}, {@code OFF}
   * @return the build version
   * @throws ClientException {@link ClientErrorCodes#STARTUP} naming every missing requirement when
   *     validation fails; {@link ClientErrorCodes#INVALID_ARGUMENT} for another level or a
   *     directory that cannot be created or written; {@link ClientErrorCodes#INVALID_STATE} when
   *     initialized with other arguments before. Logging is unchanged on every failure
   */
  public static String initializeEmbedded(String logDirectory, String level) {
    return EmbeddedInitialization.initialize(logDirectory, level);
  }

  private static void requireAddress(long arrowArrayStreamAddress) {
    if (arrowArrayStreamAddress == 0) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT, "the Arrow stream address is zero");
    }
  }

  /**
   * One row per property of every node and relationship table: {@code table}, {@code kind} ({@code
   * NODE} or {@code REL}), {@code property}, {@code type}, {@code support} ({@code SUPPORTED} or
   * {@code UNSUPPORTED} values), {@code primary_key}, and {@code index_mode}, the current access
   * mode of an index on the property or null. Ordered by native catalog set order, then property
   * order. Exported into the consumer-allocated stream at {@code arrowArrayStreamAddress}, as every
   * session table is: {@code STRING} as {@code large_utf8}, {@code INT64} as {@code int64}, and
   * {@code BOOL} as {@code bool}; the table's bytes are held in {@code CLIENT_RESULTS} until the
   * stream and its batches are released.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for address zero, before
   *     anything is allocated
   */
  public void catalog(long arrowArrayStreamAddress) {
    requireOpen();
    requireAddress(arrowArrayStreamAddress);
    try {
      exportTable(ClientTables.catalog(database), "catalog", arrowArrayStreamAddress);
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /**
   * Candidates for the word that ends at code-point offset {@code cursor} of {@code text}: {@code
   * candidate}, {@code kind} ({@code KEYWORD}, {@code LABEL}, {@code REL_TYPE}, or {@code
   * PROPERTY}), and {@code replace_start}, the code-point offset where the word starts. Grammar
   * keywords and, where the grammar accepts an identifier, catalog names that start with the word,
   * case-insensitively, ordered by kind, then name. Malformed text never fails.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a cursor outside the text
   *     or address zero
   */
  public void completions(String text, int cursor, long arrowArrayStreamAddress) {
    requireOpen();
    requireAddress(arrowArrayStreamAddress);
    if (text == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "text is null");
    }
    if (cursor < 0 || cursor > text.codePointCount(0, text.length())) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "cursor "
              + cursor
              + " is outside the text of "
              + text.codePointCount(0, text.length())
              + " code points");
    }
    try {
      Completions completions = Parser.completions(text, cursor);
      String word =
          text.substring(
              text.offsetByCodePoints(0, completions.replaceStart()),
              text.offsetByCodePoints(0, cursor));
      exportTable(
          ClientTables.completions(database, completions, word),
          "completions",
          arrowArrayStreamAddress);
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /**
   * Prepares {@code query} without executing it and returns its explanation as {@code line} rows:
   * mode {@code 0} is the physical plan, mode {@code 1} the code generation report.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for any other mode or address
   *     zero, or a preparation failure as for {@link #prepare}
   */
  public void explain(String query, int mode, long arrowArrayStreamAddress) {
    explain(query, mode, arrowArrayStreamAddress, "UTC");
  }

  /** {@link #explain(String, int, long)} under the session time zone {@code zone}. */
  public void explain(String query, int mode, long arrowArrayStreamAddress, String zone) {
    requireOpen();
    requireAddress(arrowArrayStreamAddress);
    if (mode != 0 && mode != 1) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT, "explain mode " + mode + " is not 0 or 1");
    }
    if (query == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "query is null");
    }
    try (Connection connection = connect(zone)) {
      PreparedStatement statement = connection.prepare(query);
      exportTable(
          ClientTables.lines(mode == 0 ? statement.explain() : statement.explainCodegen()),
          "explain",
          arrowArrayStreamAddress);
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /**
   * The execution profile of a handle whose stream ended: {@code pipeline}, {@code operator},
   * {@code operator_name}, {@code metric}, and {@code value}. Per pipeline, its own metrics come
   * first with operator {@code -1} and a null name, then every metric of each of its operators. It
   * stays available after the handle was exported and its stream released.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_STATE} if the handle's stream has not
   *     ended, or it failed or was cancelled; {@link ClientErrorCodes#INVALID_ARGUMENT} for address
   *     zero
   */
  public void profile(long resultHandle, long arrowArrayStreamAddress) {
    requireOpen();
    requireAddress(arrowArrayStreamAddress);
    Entry entry = resolve(resultHandle);
    ClientTable profile = entry.profile;
    State state = entry.state.get();
    if (profile == null || state == State.FAILED || state == State.CANCELLED) {
      throw new ClientException(
          ClientErrorCodes.INVALID_STATE,
          "handle " + resultHandle + " is " + state + " and has no profile yet");
    }
    try {
      exportTable(profile, "profile", arrowArrayStreamAddress);
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /**
   * The database memory status: {@code section} ({@code BUDGET}, {@code POOL}, or {@code HOLDER}),
   * {@code name}, {@code pool} (null for the budget), {@code metric}, and {@code value}. Never
   * blocks reservations or releases. The status is read before the table's own export reserves
   * anything, so it never lists itself.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for address zero
   */
  public void memoryStatus(long arrowArrayStreamAddress) {
    requireOpen();
    requireAddress(arrowArrayStreamAddress);
    try {
      exportTable(
          ClientTables.memoryStatus(database.memoryStatus()),
          "memory status",
          arrowArrayStreamAddress);
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /**
   * Closes the session; idempotent. Every later call fails with {@link
   * ClientErrorCodes#SESSION_CLOSED}. Every handle is closed as by {@link #closeResult}, and every
   * exported stream that has not ended is cancelled and awaited too, with one shared join-timeout
   * deadline; arrays already handed out stay valid until released. Then an owned database is
   * closed.
   *
   * @throws ClientException {@link ClientErrorCodes#TIMEOUT} if a run did not stop in time, or the
   *     mapped failure of closing an owned database
   */
  @Override
  public void close() {
    if (!closing.compareAndSet(false, true)) {
      return;
    }
    closed = true;
    long deadline = deadline();
    ClientException failure = null;
    for (Entry entry : entries.values()) {
      try {
        closeEntry(entry, deadline, true);
      } catch (ClientException entryFailure) {
        failure = failure == null ? entryFailure : failure;
      }
    }
    parameterSets.clear();
    if (ownsDatabase) {
      try {
        database.close();
      } catch (Throwable databaseFailure) {
        failure = failure == null ? ClientErrors.map(databaseFailure) : failure;
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  /**
   * Moves {@code entry} to closed, removes it, and closes its connection, which cancels a running
   * execution. The thread that moves it out of a state that holds the result closes the result,
   * which cancels a stream that has not ended and releases its untaken batches; an exported result
   * belongs to its export, which releases it with the stream's release, and is cancelled and
   * awaited only when {@code cancelExported}.
   */
  private void closeEntry(Entry entry, long deadlineNanos, boolean cancelExported) {
    // A close is a cancel for a run: one that claimed the handle but has not yet entered execute
    // fails on the closed connection, and that failure must map to the cancellation diagnostic.
    entry.cancelRequested = true;
    State previous = entry.state.getAndSet(State.CLOSED);
    entries.remove(entry.handle, entry);
    // Closing the connection cancels its execution; an exported stream keeps running, and its
    // production's end drops the connection.
    Connection connection = entry.connection;
    if (connection != null && previous != State.EXPORTED) {
      connection.close();
    }
    switch (previous) {
      case STREAMING, CANCELLED -> {
        QueryResult result = entry.result;
        if (result != null) {
          try {
            result.close();
          } catch (QueryExecutionException timeout) {
            throw stopTimeout(entry);
          }
        }
      }
      case RUNNING -> {
        if (!awaitFinished(entry, deadlineNanos)) {
          throw stopTimeout(entry);
        }
      }
      case EXPORTED -> {
        if (cancelExported) {
          QueryResult result = entry.result;
          result.cancel();
          if (!result.awaitProductionEnded(Math.max(0, deadlineNanos - System.nanoTime()))) {
            throw stopTimeout(entry);
          }
        }
      }
      case PREPARED, FAILED, CLOSED -> {}
    }
  }

  private ClientException stopTimeout(Entry entry) {
    return new ClientException(
        ClientErrorCodes.TIMEOUT,
        "the run of handle "
            + entry.handle
            + " did not stop within "
            + database.options().execution().joinTimeout()
            + "; it releases its result when it ends");
  }

  private static boolean awaitFinished(Entry entry, long deadlineNanos) {
    long remaining = deadlineNanos - System.nanoTime();
    try {
      return entry.finished.await(Math.max(0, remaining), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private long deadline() {
    return System.nanoTime() + database.options().execution().joinTimeout().toNanos();
  }

  /** The number of result handles in the table; for tests in this package. */
  int openHandleCount() {
    return entries.size();
  }

  /** The number of parameter sets no prepare consumed and nobody closed. */
  public int openParameterSetCount() {
    return parameterSets.size();
  }

  /** Whether {@code handle} still holds its connection or its plan; for tests in this package. */
  boolean holdsExecution(long handle) {
    Entry entry = entries.get(handle);
    return entry != null && (entry.connection != null || entry.statement != null);
  }

  /**
   * Waits up to {@code timeoutNanos} for the production of {@code handle}'s result to end; true
   * when it ended or the handle holds no result. For tests in this package.
   */
  boolean awaitProductionEnded(long handle, long timeoutNanos) {
    Entry entry = entries.get(handle);
    QueryResult result = entry == null ? null : entry.result;
    return result == null || result.awaitProductionEnded(timeoutNanos);
  }

  /** The owned or borrowed database; for tests in this package. */
  Database database() {
    return database;
  }

  /** The entry of result {@code handle}, or the client error classifying it. */
  private Entry resolve(long handle) {
    requireIssued(handle);
    Entry entry = entries.get(handle);
    if (entry == null) {
      throw parameterSets.containsKey(handle)
          ? wrongKind(handle, "a parameter set")
          : stale(handle);
    }
    return entry;
  }

  /** The parameter set of {@code handle}, or the client error classifying it. */
  private ParameterSet resolveParameters(long handle) {
    requireIssued(handle);
    ParameterSet set = parameterSets.get(handle);
    if (set == null) {
      throw entries.containsKey(handle) ? wrongKind(handle, "a result") : stale(handle);
    }
    return set;
  }

  /** Fails unless this session issued {@code handle}. */
  private void requireIssued(long handle) {
    requireOpen();
    if (handle <= 0) {
      throw invalid(handle);
    }
    long owner = handle >>> SEQUENCE_BITS;
    long sequence = handle & SEQUENCE_MASK;
    if (owner != sessionId) {
      if (owner == 0 || owner > SESSION_IDS.get()) {
        throw invalid(handle);
      }
      throw new ClientException(
          ClientErrorCodes.FOREIGN_HANDLE, "handle " + handle + " belongs to another session");
    }
    if (sequence == 0 || sequence > sequences.get()) {
      throw invalid(handle);
    }
  }

  private void requireOpen() {
    if (closed) {
      throw sessionClosed();
    }
  }

  private static ClientException sessionClosed() {
    return new ClientException(ClientErrorCodes.SESSION_CLOSED, "the client session is closed");
  }

  private static ClientException invalid(long handle) {
    return new ClientException(
        ClientErrorCodes.INVALID_HANDLE, "handle " + handle + " was never issued");
  }

  private static ClientException wrongKind(long handle, String kind) {
    return new ClientException(
        ClientErrorCodes.INVALID_HANDLE, "handle " + handle + " is " + kind + " handle");
  }

  private static ClientException stale(long handle) {
    return new ClientException(
        ClientErrorCodes.STALE_HANDLE, "handle " + handle + " was already closed");
  }

  private static ClientException cancelled(long handle) {
    return new ClientException(
        QueryExecutionException.CANCELLED,
        QueryExecutionException.CANCELLED + ": the run of handle " + handle + " was cancelled");
  }

  /**
   * One parameter set: values by name, replaced as a whole under the set's lock, so a setter that
   * fails leaves the set unchanged.
   */
  private static final class ParameterSet {

    final long handle;
    private QueryParameters values = QueryParameters.empty();

    ParameterSet(long handle) {
      this.handle = handle;
    }

    synchronized QueryParameters values() {
      return values;
    }

    synchronized void set(String name, UnaryOperator<QueryParameters> update) {
      if (name == null || name.isEmpty()) {
        throw new ClientException(
            ClientErrorCodes.INVALID_ARGUMENT, "a parameter name must not be null or empty");
      }
      try {
        values = update.apply(values);
      } catch (IllegalArgumentException invalid) {
        throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalid.getMessage());
      }
    }
  }

  /** The lifecycle of one handle; every transition is a compare-and-set or a final get-and-set. */
  private enum State {
    PREPARED,
    RUNNING,
    /**
     * Running produced its first batch, ended, or both; the result's stream belongs to the handle.
     */
    STREAMING,
    FAILED,
    CANCELLED,
    /** Streaming, and the result now belongs to its Arrow export. */
    EXPORTED,
    CLOSED
  }

  /**
   * One handle: its state, its connection and prepared statement until its production ended, its
   * result once run, and its profile table once its stream ended.
   */
  private static final class Entry {

    final long handle;
    final AtomicReference<State> state = new AtomicReference<>(State.PREPARED);

    /** Counted down when a claimed run ends, whatever its outcome. */
    final CountDownLatch finished = new CountDownLatch(1);

    volatile Connection connection;
    volatile PreparedStatement statement;
    volatile boolean cancelRequested;

    /** Written by the run before it publishes {@link State#STREAMING}. */
    volatile QueryResult result;

    /** The rendered profile of a stream that ended after publishing every batch. */
    volatile ClientTable profile;

    Entry(long handle, Connection connection, PreparedStatement statement) {
      this.handle = handle;
      this.connection = connection;
      this.statement = statement;
    }

    /**
     * Production of {@code ended} ended: keeps its profile after a success and drops the connection
     * and the plan. Runs on the thread that ended production; never throws.
     */
    void productionEnded(QueryResult ended) {
      try {
        PreparedStatement prepared = statement;
        if (ended.productionSucceeded() && prepared != null) {
          profile = ClientTables.profile(ended.plan(), ended.profile());
        }
      } catch (RuntimeException renderFailure) {
        // The handle then reports no profile; the stream is unaffected.
      } finally {
        dropExecution();
      }
    }

    /** Closes the connection and drops the plan; the handle keeps its state. */
    void dropExecution() {
      Connection open = connection;
      connection = null;
      statement = null;
      if (open != null) {
        open.close();
      }
    }
  }
}
