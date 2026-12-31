package io.github.semyonsinchenko.ladybug4j.api;

import io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunction;
import io.github.semyonsinchenko.ladybug4j.function.spi.FunctionLibrary;
import io.github.semyonsinchenko.ladybug4j.main.client.OpenOptions;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageProvider;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Settings for opening a {@link Database}, as keys and values. Each {@code with} method returns a
 * copy with one setting changed; unset keys keep their defaults.
 *
 * <table>
 *   <caption>Settings</caption>
 *   <tr><th>Key</th><th>Value</th><th>Default</th></tr>
 *   <tr><td>{@code memory_budget_bytes}</td><td>memory for the whole database, in bytes</td>
 *       <td>80% of physical memory</td></tr>
 *   <tr><td>{@code query_memory_limit_bytes}</td><td>memory for one query, in bytes</td>
 *       <td>the database budget</td></tr>
 *   <tr><td>{@code memory_wait_timeout_ms}</td><td>how long a query waits for memory</td>
 *       <td>30 seconds</td></tr>
 *   <tr><td>{@code max_running_queries}</td><td>how many queries of all connections may run at
 *       once; later ones wait their turn as long as for memory, then fail. {@code 0} for no
 *       limit</td><td>{@code 0}</td></tr>
 *   <tr><td>{@code max_queued_queries}</td><td>how many queries may wait for their turn at once;
 *       one more fails at once. {@code 0} for no limit</td><td>{@code 0}</td></tr>
 *   <tr><td>{@code plan_cache_entries}</td><td>how many distinct query texts keep their plans,
 *       so running the same text again skips planning. {@code 0} to plan every time</td>
 *       <td>{@code 256}</td></tr>
 *   <tr><td>{@code adaptive_plans}</td><td>{@code true} to let a query plan its remaining steps
 *       again once an earlier step has produced a single row</td><td>{@code true}</td></tr>
 *   <tr><td>{@code threads}</td><td>worker threads; {@code 0} for one per processor</td>
 *       <td>{@code 0}</td></tr>
 *   <tr><td>{@code codegen}</td><td>{@code ADAPTIVE} or {@code INTERPRETED}</td>
 *       <td>the engine default, {@code ADAPTIVE}</td></tr>
 *   <tr><td>{@code optimizer_rules}</td><td>comma-separated optional rules to switch on</td>
 *       <td>none</td></tr>
 *   <tr><td>{@code disabled_optimizer_rules}</td><td>comma-separated rules to switch off</td>
 *       <td>none</td></tr>
 *   <tr><td>{@code work_dir}</td><td>a directory for temporary files of large queries</td>
 *       <td>none: no temporary files</td></tr>
 *   <tr><td>{@code max_spill_bytes}</td><td>disk quota for temporary files; {@code 0} for none; needs
 *       {@code work_dir}</td>
 *       <td>{@code 0}</td></tr>
 *   <tr><td>{@code exclusive_reads}</td><td>{@code true} when no other process changes the files
 *       while the database is open</td><td>{@code false}</td></tr>
 *   <tr><td>{@code discover_plugins}</td><td>{@code true} to also load plugins found on the class
 *       or module path</td><td>{@code false}</td></tr>
 *   <tr><td>{@code storage_provider}</td><td>the storage format to open: {@code native} or the
 *       name of an added provider</td><td>{@code native}</td></tr>
 * </table>
 *
 * <p>Plugins are added as objects: {@link #withOptimizerRule} adds an optimizer rule, {@link
 * #withResultFormat} a result format, {@link #withStorageProvider} a storage provider, {@link
 * #withByteSource} a byte source, which serves locations such as {@code s3://bucket/db}, and {@link
 * #withFunctionLibrary} a library of scalar and aggregate functions, and {@link #withTableFunction}
 * a table function. {@link #withSharedMemoryBudget} lets several databases share one memory budget.
 * They are registered in the order they are added, and plugins found by {@code discover_plugins}
 * after them.
 *
 * <p>Immutable; safe to share between threads.
 */
public final class DatabaseOptions {

  /** The keys {@link #with} accepts and how each value is read. */
  private enum Key {
    MEMORY_BUDGET_BYTES(Kind.LONG),
    QUERY_MEMORY_LIMIT_BYTES(Kind.LONG),
    MEMORY_WAIT_TIMEOUT_MS(Kind.LONG),
    THREADS(Kind.INT),
    CODEGEN(Kind.TEXT),
    OPTIMIZER_RULES(Kind.TEXT),
    DISABLED_OPTIMIZER_RULES(Kind.TEXT),
    WORK_DIR(Kind.TEXT),
    MAX_SPILL_BYTES(Kind.LONG),
    EXCLUSIVE_READS(Kind.BOOLEAN),
    DISCOVER_PLUGINS(Kind.BOOLEAN),
    STORAGE_PROVIDER(Kind.TEXT),
    MAX_RUNNING_QUERIES(Kind.INT),
    MAX_QUEUED_QUERIES(Kind.INT),
    PLAN_CACHE_ENTRIES(Kind.INT),
    ADAPTIVE_PLANS(Kind.BOOLEAN);

    private final Kind kind;

    Key(Kind kind) {
      this.kind = kind;
    }

    String text() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }

    static Key named(String text) {
      for (Key key : values()) {
        if (key.text().equals(text)) {
          return key;
        }
      }
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "unknown option '" + text + "'");
    }
  }

  private enum Kind {
    LONG,
    INT,
    BOOLEAN,
    TEXT
  }

  private static final DatabaseOptions DEFAULTS =
      new DatabaseOptions(
          Map.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null);

  private final Map<String, String> settings;
  private final List<OptimizerRule> optimizerRules;
  private final List<ResultFormat> resultFormats;
  private final List<StorageProvider> storageProviders;
  private final List<ByteSourceProvider> byteSources;
  private final List<FunctionLibrary> functionLibraries;
  private final List<TableFunction> tableFunctions;
  private final SharedMemoryBudget sharedBudget;

  private DatabaseOptions(
      Map<String, String> settings,
      List<OptimizerRule> optimizerRules,
      List<ResultFormat> resultFormats,
      List<StorageProvider> storageProviders,
      List<ByteSourceProvider> byteSources,
      List<FunctionLibrary> functionLibraries,
      List<TableFunction> tableFunctions,
      SharedMemoryBudget sharedBudget) {
    this.settings = settings;
    this.optimizerRules = optimizerRules;
    this.resultFormats = resultFormats;
    this.storageProviders = storageProviders;
    this.byteSources = byteSources;
    this.functionLibraries = functionLibraries;
    this.tableFunctions = tableFunctions;
    this.sharedBudget = sharedBudget;
  }

  /** No settings: every key has its default. */
  public static DatabaseOptions defaults() {
    return DEFAULTS;
  }

  /**
   * A copy with {@code key} set to {@code value}.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for an unknown key, a null
   *     value, or a value that is not a number or boolean where the key needs one
   */
  public DatabaseOptions with(String key, String value) {
    if (key == null || value == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "option key or value is null");
    }
    parse(Key.named(key), value);
    Map<String, String> copy = new LinkedHashMap<>(settings);
    copy.put(key, value);
    return new DatabaseOptions(
        Collections.unmodifiableMap(copy),
        optimizerRules,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        tableFunctions,
        sharedBudget);
  }

  /**
   * A copy that adds the optimizer rule {@code rule} after the rules added so far. The rule's name
   * and placement are checked when the database opens.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null rule
   */
  public DatabaseOptions withOptimizerRule(OptimizerRule rule) {
    if (rule == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "optimizer rule is null");
    }
    List<OptimizerRule> copy = new ArrayList<>(optimizerRules);
    copy.add(rule);
    return new DatabaseOptions(
        settings,
        List.copyOf(copy),
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        tableFunctions,
        sharedBudget);
  }

  /**
   * A copy that adds the result format {@code format} after the formats added so far. A connection
   * selects it by name; names are checked when the database opens.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null format
   */
  public DatabaseOptions withResultFormat(ResultFormat format) {
    if (format == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "result format is null");
    }
    List<ResultFormat> copy = new ArrayList<>(resultFormats);
    copy.add(format);
    return new DatabaseOptions(
        settings,
        optimizerRules,
        List.copyOf(copy),
        storageProviders,
        byteSources,
        functionLibraries,
        tableFunctions,
        sharedBudget);
  }

  /**
   * A copy that adds the storage provider {@code provider} after the providers added so far. The
   * {@code storage_provider} option selects it by name; names are checked when the database opens.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null provider
   */
  public DatabaseOptions withStorageProvider(StorageProvider provider) {
    if (provider == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "storage provider is null");
    }
    List<StorageProvider> copy = new ArrayList<>(storageProviders);
    copy.add(provider);
    return new DatabaseOptions(
        settings,
        optimizerRules,
        resultFormats,
        List.copyOf(copy),
        byteSources,
        functionLibraries,
        tableFunctions,
        sharedBudget);
  }

  /**
   * A copy that adds the byte source {@code source} after the byte sources added so far: a database
   * at a location {@code scheme://...} reads its bytes through the source of that scheme. Plain
   * paths are always read from local files; schemes are checked when the database opens.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null byte source
   */
  public DatabaseOptions withByteSource(ByteSourceProvider source) {
    if (source == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "byte source is null");
    }
    List<ByteSourceProvider> copy = new ArrayList<>(byteSources);
    copy.add(source);
    return new DatabaseOptions(
        settings,
        optimizerRules,
        resultFormats,
        storageProviders,
        List.copyOf(copy),
        functionLibraries,
        tableFunctions,
        sharedBudget);
  }

  /**
   * A copy that adds the function library {@code library} after the libraries added so far; its
   * functions are called by name in queries like built-in ones. Names are checked when the database
   * opens.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null library
   */
  public DatabaseOptions withFunctionLibrary(FunctionLibrary library) {
    if (library == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "function library is null");
    }
    List<FunctionLibrary> copy = new ArrayList<>(functionLibraries);
    copy.add(library);
    return new DatabaseOptions(
        settings,
        optimizerRules,
        resultFormats,
        storageProviders,
        byteSources,
        List.copyOf(copy),
        tableFunctions,
        sharedBudget);
  }

  /**
   * A copy that adds the table function {@code function} after the table functions added so far;
   * queries call it with {@code CALL name(...)}. Names are checked when the database opens.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null table function
   */
  public DatabaseOptions withTableFunction(TableFunction function) {
    if (function == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "table function is null");
    }
    List<TableFunction> copy = new ArrayList<>(tableFunctions);
    copy.add(function);
    return new DatabaseOptions(
        settings,
        optimizerRules,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        List.copyOf(copy),
        sharedBudget);
  }

  /** A copy with the database memory budget set to {@code bytes}. */
  public DatabaseOptions withMemoryBudgetBytes(long bytes) {
    return with(Key.MEMORY_BUDGET_BYTES.text(), Long.toString(bytes));
  }

  /**
   * A copy whose database shares {@code budget} with every other database opened with it: together
   * they never use more memory than the shared budget. The database's own budget is the smaller of
   * {@code memory_budget_bytes} and the shared budget.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a null budget
   */
  public DatabaseOptions withSharedMemoryBudget(SharedMemoryBudget budget) {
    if (budget == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "shared memory budget is null");
    }
    return new DatabaseOptions(
        settings,
        optimizerRules,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        tableFunctions,
        budget);
  }

  /** A copy with {@code threads} worker threads; {@code 0} for one per processor. */
  public DatabaseOptions withThreads(int threads) {
    return with(Key.THREADS.text(), Integer.toString(threads));
  }

  /**
   * A copy that lets large queries write temporary files to {@code directory} and keeps query
   * statistics there between runs.
   */
  public DatabaseOptions withWorkDirectory(Path directory) {
    if (directory == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "work directory is null");
    }
    return with(Key.WORK_DIR.text(), directory.toString());
  }

  /** The settings given so far, by key, in the order they were first set. */
  public Map<String, String> settings() {
    return settings;
  }

  /** The optimizer rules added so far, in order. */
  public List<OptimizerRule> optimizerRules() {
    return optimizerRules;
  }

  /** The result formats added so far, in order. */
  public List<ResultFormat> resultFormats() {
    return resultFormats;
  }

  /** The storage providers added so far, in order. */
  public List<StorageProvider> storageProviders() {
    return storageProviders;
  }

  /** The byte sources added so far, in order. */
  public List<ByteSourceProvider> byteSources() {
    return byteSources;
  }

  /** The function libraries added so far, in order. */
  public List<FunctionLibrary> functionLibraries() {
    return functionLibraries;
  }

  /** The table functions added so far, in order. */
  public List<TableFunction> tableFunctions() {
    return tableFunctions;
  }

  /**
   * The engine options these settings select, checked as a whole.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a value the engine
   *     refuses
   */
  io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions engineOptions() {
    var engine =
        OpenOptions.of(
            longOr(
                Key.MEMORY_BUDGET_BYTES,
                io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions
                    .defaultMemoryBudgetBytes()),
            (int) longOr(Key.THREADS, 0),
            settings.getOrDefault(Key.CODEGEN.text(), OpenOptions.defaultCodegenMode()),
            names(Key.OPTIMIZER_RULES),
            names(Key.DISABLED_OPTIMIZER_RULES),
            settings.getOrDefault(Key.WORK_DIR.text(), ""),
            longOr(Key.MAX_SPILL_BYTES, 0));
    try {
      if (settings.containsKey(Key.QUERY_MEMORY_LIMIT_BYTES.text())) {
        engine = engine.withQueryMemoryLimitBytes(longOr(Key.QUERY_MEMORY_LIMIT_BYTES, 0));
      }
      if (settings.containsKey(Key.MEMORY_WAIT_TIMEOUT_MS.text())) {
        engine =
            engine.withMemoryWaitTimeout(Duration.ofMillis(longOr(Key.MEMORY_WAIT_TIMEOUT_MS, 0)));
      }
      if (settings.containsKey(Key.MAX_RUNNING_QUERIES.text())) {
        engine = engine.withMaxRunningQueries((int) longOr(Key.MAX_RUNNING_QUERIES, 0));
      }
      if (settings.containsKey(Key.MAX_QUEUED_QUERIES.text())) {
        engine = engine.withMaxQueuedQueries((int) longOr(Key.MAX_QUEUED_QUERIES, 0));
      }
      if (settings.containsKey(Key.PLAN_CACHE_ENTRIES.text())) {
        engine = engine.withPlanCacheEntries((int) longOr(Key.PLAN_CACHE_ENTRIES, 0));
      }
      if (settings.containsKey(Key.ADAPTIVE_PLANS.text())) {
        engine =
            engine.withAdaptivePlans(Boolean.parseBoolean(settings.get(Key.ADAPTIVE_PLANS.text())));
      }
      if (sharedBudget != null) {
        engine = engine.withSharedBudget(sharedBudget.engineBudget());
      }
      if (settings.containsKey(Key.EXCLUSIVE_READS.text())) {
        engine =
            engine.withExclusiveReads(
                Boolean.parseBoolean(settings.get(Key.EXCLUSIVE_READS.text())));
      }
    } catch (IllegalArgumentException invalid) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalid.getMessage());
    }
    return OpenOptions.withPlugins(
        engine,
        new OpenOptions.Plugins(
            optimizerRules,
            resultFormats,
            storageProviders,
            byteSources,
            functionLibraries,
            tableFunctions,
            settings.getOrDefault(
                Key.STORAGE_PROVIDER.text(),
                io.github.semyonsinchenko.ladybug4j.main.NativeStorageProvider.NAME),
            Boolean.parseBoolean(settings.getOrDefault(Key.DISCOVER_PLUGINS.text(), "false"))));
  }

  private long longOr(Key key, long fallback) {
    String value = settings.get(key.text());
    return value == null ? fallback : ((Number) parse(key, value)).longValue();
  }

  private String[] names(Key key) {
    String value = settings.getOrDefault(key.text(), "").strip();
    if (value.isEmpty()) {
      return new String[0];
    }
    String[] names = value.split(",");
    for (int i = 0; i < names.length; i++) {
      names[i] = names[i].strip();
    }
    return names;
  }

  private static Object parse(Key key, String value) {
    try {
      return switch (key.kind) {
        case LONG -> Long.parseLong(value.strip());
        case INT -> Integer.parseInt(value.strip());
        case BOOLEAN -> {
          if (!value.equals("true") && !value.equals("false")) {
            throw new NumberFormatException();
          }
          yield Boolean.parseBoolean(value);
        }
        case TEXT -> value;
      };
    } catch (NumberFormatException invalid) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "option "
              + key.text()
              + ": '"
              + value
              + "' is not a "
              + key.kind.name().toLowerCase(java.util.Locale.ROOT));
    }
  }
}
