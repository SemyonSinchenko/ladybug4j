package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The {@code main} contract catalog: exactly one support entry for every public contract type of
 * this module, including the launcher, the registry/matrix infrastructure, and the client facade,
 * plus the client facade's placeholders.
 */
public final class MainContracts {

  /** The opened-database entry contract. */
  public static final SupportEntry DATABASE =
      partial(
          "main",
          "Database",
          "LBJ-main-database",
          Set.of(StateOwnership.EXECUTION_GLOBAL, StateOwnership.DURABLE),
          "read-only open behind the pending-artifact gate with catalog, storage, index store, "
              + "statistics, a bounded worker pool, and the code generation backend with its "
              + "bounded stage cache; executes the operators the processor entries list");

  /** Options of an opened read-only database. */
  public static final SupportEntry DATABASE_OPTIONS =
      implemented(
          "main",
          "DatabaseOptions",
          "LBJ-main-database-options",
          Set.of(),
          "execution limits with finite timeouts, a per-query native memory limit, and the code"
              + " generation options: interpreted, eager, tiered, or adaptive mode, cache capacity,"
              + " source budget, compile timeout, dense threshold, and verification, and the"
              + " temporal adjacency option");

  /** The built-in native storage provider. */
  public static final SupportEntry NATIVE_STORAGE_PROVIDER =
      implemented(
          "main",
          "NativeStorageProvider",
          "LBJ-main-native-storage-provider",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the built-in default storage provider `native`: Ladybug v49 files read-only, with page"
              + " cache, rebuilt indexes and native planner statistics behind its storage handle");

  /** A database's registered storage providers. */
  public static final SupportEntry STORAGE_PROVIDERS =
      implemented(
          "main",
          "StorageProviders",
          "LBJ-main-storage-providers",
          Set.of(),
          "the storage providers a database registers, native first, then the ones the options add,"
              + " then discovered ones, and the one it opens with; names unique and"
              + " case-sensitive");

  /** A database's plugin function libraries. */
  public static final SupportEntry FUNCTION_LIBRARIES =
      implemented(
          "main",
          "FunctionLibraries",
          "LBJ-main-function-libraries",
          Set.of(),
          "the plugin function libraries and table functions a database registers after the"
              + " built-in ones, from the options, then discovered ones; checked as one function"
              + " registry and one table-function registry when the database opens");

  /** A database's registered byte sources. */
  public static final SupportEntry BYTE_SOURCES =
      implemented(
          "main",
          "ByteSources",
          "LBJ-main-byte-sources",
          Set.of(),
          "the byte sources a database registers, local files first, then the ones the options"
              + " add, then discovered ones; resolves a location to the source of its scheme;"
              + " schemes unique and case-insensitive");

  /** A database's registered result formats. */
  public static final SupportEntry RESULT_FORMATS =
      implemented(
          "main",
          "ResultFormats",
          "LBJ-main-result-formats",
          Set.of(),
          "the result formats a database registers: the built-in arrow format first, then the"
              + " formats the options add, then discovered ones; names unique and case-sensitive");

  /** The database's bound on executions running at once. */
  public static final SupportEntry QUERY_ADMISSION =
      implemented(
          "main",
          "QueryAdmission",
          "LBJ-main-query-admission",
          Set.of(),
          "at most max_running_queries executions of all connections produce at once, from"
              + " admission to the end of production; later ones wait in arrival order for the"
              + " memory wait timeout, then fail with LBJ-processor-admission-timeout; a connection"
              + " interrupt or close and the database close cancel a waiter; 0 admits every"
              + " execution");

  /** The database's plans by query text, shared by its connections. */
  public static final SupportEntry PLAN_CACHE =
      implemented(
          "main",
          "PlanCache",
          "LBJ-main-plan-cache",
          Set.of(),
          "plans of at most plan_cache_entries query texts (256 by default, least recently used"
              + " evicted, 0 off), one per parameter signature and session time zone, shared by"
              + " all connections; a hit is used only when planner statistics re-collected for"
              + " its bound statement equal those it was optimized with, so a changed index"
              + " access mode plans again; plans whose SKIP or LIMIT read a parameter and failed"
              + " preparations are not cached; emptied when the database closes; hits and"
              + " plannings are counted by miss reason (new text, new signature, changed"
              + " statistics, value-dependent plan) and reported by Database.planCacheStatus()");

  /** Whether a database builds temporal adjacencies. */
  public static final SupportEntry TEMPORAL_ADJACENCY_OPTIONS =
      implemented(
          "main",
          "TemporalAdjacencyOptions",
          "LBJ-main-temporal-adjacency-options",
          Set.of(),
          "OFF (never built), AUTO (the default: built on first use by a planned extend) or"
              + " EAGER with a table.property list built at open; an unknown table or property, or"
              + " a property type other than INT64, INT32, DATE or a timestamp type, fails the"
              + " open naming the table, the property and the type");

  /** The per-session connection contract. */
  public static final SupportEntry CONNECTION =
      partial(
          "main",
          "Connection",
          "LBJ-main-connection",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "prepare through parse, bind, optimize with statistics, physical mapping, and code"
              + " generation lowering, with typed query parameter values bound at prepare when"
              + " complete; execute with values overriding the prepare-time ones in a fresh"
              + " read-only transaction with one fixed stage binding per execution; interrupt;"
              + " read-only, with the operators the processor entries list");

  /** The prepared statement contract. */
  public static final SupportEntry PREPARED_STATEMENT =
      partial(
          "main",
          "PreparedStatement",
          "LBJ-main-prepared-statement",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "physical plan executable repeatedly, also from several connections, with its"
              + " generated-stage state and explainCodegen report; one newest plan per parameter"
              + " signature, reused for values of the same types and planned again for other types"
              + " or a parameter SKIP/LIMIT, deferred until the first execution with every value;"
              + " read-only, with the operators the processor entries list");

  /** Typed query parameter values. */
  public static final SupportEntry QUERY_PARAMETERS =
      implemented(
          "main",
          "QueryParameters",
          "LBJ-main-query-parameters",
          Set.of(),
          "immutable values by name: untyped null, BOOL, every integer width from INT8 to UINT64"
              + " (range-checked; UINT64 as its 64 bits), DATE, TIMESTAMP, TIMESTAMP_SEC,"
              + " TIMESTAMP_MS and TIMESTAMP_NS from a LocalDateTime and TIMESTAMP_TZ from an"
              + " Instant (digits below the unit and counts outside INT64 rejected, never rounded),"
              + " each timestamp type from its raw count, INTERVAL from its months, days and"
              + " microseconds, and STRING (valid UTF-16)");

  /** The query result contract. */
  public static final SupportEntry QUERY_RESULT =
      partial(
          "main",
          "QueryResult",
          "LBJ-main-query-result",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "flat typed rows in a result scope readable until closed, with the execution profile; "
              + "fixed-width, Boolean, string, and internal-ID columns; its bytes are held under "
              + "its own 'result <executionId>' CLIENT_RESULTS holder until closed");

  /** The API-surface write path. */
  public static final SupportEntry WRITE_PATH =
      placeholder("main", "WritePath", "LBJ-main-write-path", Set.of(StateOwnership.DURABLE));

  /** The API-surface DDL execution path. */
  public static final SupportEntry DDL_EXECUTION =
      placeholder("main", "DdlExecution", "LBJ-main-ddl-execution", Set.of(StateOwnership.DURABLE));

  /** Distribution entry point and CLI surface. */
  public static final SupportEntry LAUNCHER =
      implemented(
          "main",
          "Launcher",
          "LBJ-main-launcher",
          Set.of(),
          "CLI launcher: --version and --support-matrix output, module and platform validation, "
              + "the "
              + CapabilityLevel.F0.publishedName()
              + " inspect command, and the "
              + CapabilityLevel.W0.publishedName()
              + " wal inspect command");

  /** Named-requirement startup validation before any query processing. */
  public static final SupportEntry STARTUP_VALIDATOR =
      implemented(
          "main",
          "StartupValidator",
          "LBJ-main-startup-validator",
          Set.of(),
          "JDK 25, native-access and java.nio options, and little-endian x86-64 Linux/POSIX checks;"
              + " the Vector API module is optional");

  /** Composition root assembling the complete support registry from module catalogs. */
  public static final SupportEntry LADYBUG_SUPPORT_REGISTRY =
      implemented(
          "main",
          "LadybugSupportRegistry",
          "LBJ-main-support-registry",
          Set.of(),
          "explicit composition of every runtime contract catalog, exactly once each");

  /** Deterministic registry-to-JSON serialization backing the committed matrix. */
  public static final SupportEntry SUPPORT_MATRIX =
      implemented(
          "main",
          "SupportMatrix",
          "LBJ-main-support-matrix",
          Set.of(),
          "byte-identical JSON serialization; contracts ordered by diagnostic identifier");

  /** Storage-to-optimizer statistics translation over open storage handles. */
  public static final SupportEntry PLANNER_STATISTICS_COLLECTOR =
      implemented(
          "main",
          "PlannerStatisticsCollector",
          "LBJ-main-planner-statistics-collector",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "lazy per-table translation of native node-table cardinality, HyperLogLog distinct "
              + "values (HEURISTIC for a column without HyperLogLog), primary-key index mode, "
              + "and CSR direction degree facts of a clean v0.22.1 file into an optimizer "
              + "statistics snapshot tagged by database ID and checkpointed header state, cached "
              + "for the life of the storage handles only after a whole call succeeds; a "
              + "bounded lock wait, and no lease, pin, or buffer after collection");

  /** The foreign-facing client facade. */
  public static final SupportEntry CLIENT_SESSION =
      partial(
          "main",
          "ClientSession",
          "LBJ-main-client-session",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "primitive-in facade over an owned or borrowed database: opaque generation-safe"
              + " handles, prepare, run on the caller's thread, cancel from any thread, close"
              + " ordering, Arrow C stream export of results and of the catalog, completions,"
              + " explain, profile, and memory-status tables, and one embedded initialization of"
              + " startup validation and file logging; query parameters through parameter-set"
              + " handles with typed setters, consumed by prepare");

  /** The public Java API's database. */
  public static final SupportEntry API_DATABASE =
      implemented(
          "api",
          "Database",
          "LBJ-api-database",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "read-only open after startup validation with checked options; connect; close");

  /** The public Java API's open options. */
  public static final SupportEntry API_DATABASE_OPTIONS =
      implemented(
          "api",
          "DatabaseOptions",
          "LBJ-api-database-options",
          Set.of(),
          "string keys and values checked at set and at open: memory budget, query memory limit,"
              + " memory wait timeout, threads, codegen mode, optimizer rules on and off, spill"
              + " directory and quota, exclusive reads; a shared memory budget");

  /** The public Java API's memory budget shared by several databases. */
  public static final SupportEntry API_SHARED_MEMORY_BUDGET =
      implemented(
          "api",
          "SharedMemoryBudget",
          "LBJ-api-shared-memory-budget",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "a memory budget several databases of one process share through their options: size,"
              + " used bytes and open databases");

  /** The public Java API's connection. */
  public static final SupportEntry API_CONNECTION =
      implemented(
          "api",
          "Connection",
          "LBJ-api-connection",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "time zone, prepare, query and execute with parameter values, interrupt, close");

  /** The public Java API's prepared statement. */
  public static final SupportEntry API_PREPARED_STATEMENT =
      implemented(
          "api",
          "PreparedStatement",
          "LBJ-api-prepared-statement",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "query text and plan explanation; executable repeatedly");

  /** The public Java API's query result. */
  public static final SupportEntry API_QUERY_RESULT =
      implemented(
          "api",
          "QueryResult",
          "LBJ-api-query-result",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "column names and Cypher type names; one Arrow reader over the streamed batches"
              + " through the Arrow C stream export; cancel; close");

  /** The public Java API's parameter values. */
  public static final SupportEntry API_QUERY_PARAMETERS =
      implemented(
          "api",
          "QueryParameters",
          "LBJ-api-query-parameters",
          Set.of(),
          "the typed values of the engine's query parameters, out-of-range values failing with"
              + " the invalid-argument client code");

  /** The single exception type of the client facade and the public Java API. */
  public static final SupportEntry CLIENT_EXCEPTION =
      implemented(
          "api",
          "ClientException",
          "LBJ-main-client-exception",
          Set.of(),
          "stable code, message, and code-point span on the original query; no cause");

  /** The stable codes of the client facade's own errors. */
  public static final SupportEntry CLIENT_ERROR_CODES =
      implemented(
          "api",
          "ClientErrorCodes",
          "LBJ-main-client-error-codes",
          Set.of(),
          "parser, binder, open, invalid, foreign, and stale handle, session closed, invalid state,"
              + " invalid argument, timeout, startup, and internal codes");

  /** The Arrow C Data Interface export of client results and session tables. */
  public static final SupportEntry ARROW_EXPORT =
      implemented(
          "main",
          "ArrowExport",
          "LBJ-main-arrow-export",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          CapabilityLevel.A0.publishedName()
              + " ArrowArrayStream export into a consumer-allocated struct, streamed from the"
              + " running query with one array per result batch: INT64, SERIAL (int64), INT32,"
              + " INT16, INT8, UINT64, UINT32, UINT16, UINT8, DOUBLE, FLOAT, DATE (date32),"
              + " TIMESTAMP (timestamp(us)), TIMESTAMP_SEC (timestamp(s)), TIMESTAMP_MS"
              + " (timestamp(ms)), TIMESTAMP_NS (timestamp(ns)), TIMESTAMP_TZ (timestamp(us,"
              + " UTC)),"
              + " INTERNAL_ID (struct<offset, table>), INT128 (decimal128(38, 0)) and DECIMAL(p, s)"
              + " of precision above 18 (decimal128(p, s)) as whole-batch views of the batch's own"
              + " buffers, STRING as zero-copy large_utf8 with per-batch offsets and bytes, BOOL"
              + " bit-packed as one counted interop copy per batch, DECIMAL(p, s) of precision 18"
              + " or less as decimal128(p, s) widened to 16 bytes, one counted decimal-widening"
              + " copy per batch, INTERVAL as month_day_nano (tin), one counted interval conversion"
              + " per batch, also for nested leaves, whose other buffers stay borrowed, a visible"
              + " time part beyond about 292 years failing its batch with"
              + " LBJ-main-arrow-export-interval-range; UINT128 has no export, as in native;"
              + " get_next has one consumer"
              + " and reports query failures through get_last_error; bytes stay in CLIENT_RESULTS"
              + " until each array's release, from any thread and after the database closed; a"
              + " process-wide count of live exports. Query-admitted LIST, ARRAY, STRUCT, MAP and"
              + " UNION columns export with recursive complete child schemas: list (+l), fixed-size"
              + " list (+w:<size>), struct (+s), map (+m of a non-nullable entries struct of a"
              + " non-nullable KEY and a nullable VALUE), and dense union (+ud:0..n-1, nullable"
              + " field, no validity buffer, a null union as type 0 with a null member value, each"
              + " row's stored tag as its type ID, a recorded divergence for same-typed members),"
              + " nested STRING children as utf8, nested DECIMAL and UINT128 leaves without an"
              + " export, and zero-copy descendant buffers of the one materialized result; a map"
              + " with a null key fails its batch with native's conversion text, earlier batches"
              + " staying valid. Top-level NODE and REL values export as struct (+s) of their"
              + " fields in type order, with the field metadata entry ladybug4j.graph_value = node"
              + " or rel that native does not export; a top-level graph list as list (+l) of such a"
              + " value field, and a top-level RECURSIVE_REL path as struct (+s) of its _NODES and"
              + " _RELS graph lists with ladybug4j.graph_value = path, all borrowing the result"
              + " buffers");

  /**
   * The stable diagnostic of a visible {@code INTERVAL} value whose microseconds do not fit {@code
   * month_day_nano} nanoseconds.
   */
  public static final String ARROW_INTERVAL_RANGE = "LBJ-main-arrow-export-interval-range";

  /**
   * The optional Arrow Java adapter module ({@code arrow}): it depends on {@code main}, so its
   * entry lives here, like the Python package's.
   */
  public static final SupportEntry ARROW_RESULTS =
      implemented(
          "arrow",
          "ArrowResults",
          "LBJ-arrow-results",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "an Arrow Java reader over a public-API query result, importing the engine's Arrow C"
              + " stream export into a caller's allocator; the engine never depends on Arrow Java");

  /**
   * The optional Bolt plugin module ({@code bolt}): it depends on {@code main}, so its entries live
   * here, like the Arrow adapter's.
   */
  public static final SupportEntry BOLT_RESULT_FORMAT =
      implemented(
          "bolt",
          "BoltResultFormat",
          "LBJ-bolt-result-format",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "the bolt result format: units of framed Bolt RECORD messages encoded from the engine's"
              + " vectors, copied once into a leased unit buffer");

  public static final SupportEntry BOLT_CONNECTION =
      implemented(
          "bolt",
          "BoltConnection",
          "LBJ-bolt-connection",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one Bolt 5.0-5.4 session over host-provided streams: handshake, authentication,"
              + " RUN/PULL/DISCARD paging, no-op read-only transactions, RESET, ROUTE and"
              + " connect-time statements; failures map to Neo4j status codes");

  public static final SupportEntry BOLT_AUTHENTICATOR =
      implemented(
          "bolt",
          "BoltAuthenticator",
          "LBJ-bolt-authenticator",
          Set.of(),
          "the host's check of a Bolt authentication token");

  /**
   * Column types the Bolt plugin cannot encode: unsigned 64-bit and 128-bit integers, decimals,
   * maps with non-string keys and internal types. A statement with such a column fails before it
   * runs.
   */
  public static final SupportEntry BOLT_COLUMN_TYPE =
      placeholder("bolt", "BoltColumnType", "LBJ-bolt-column-type");

  /** Query parameters through the client facade. */
  public static final SupportEntry CLIENT_PARAMETERS =
      implemented(
          "main",
          "ClientParameters",
          "LBJ-main-client-parameters",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "parameter-set handles in the session table, validated like result handles, with setters"
              + " for untyped null, BOOL, every integer width from INT8 to UINT64 (range-checked;"
              + " UINT64 as its 64 bits), INT128 as its two 64-bit words, DECIMAL(p, s) as the two"
              + " words of its scaled integer with its precision and scale (checked against 10^p),"
              + " DOUBLE and FLOAT (bit for bit), DATE days since the epoch, each timestamp type"
              + " as its type name and its count since the epoch in the type's unit (other type"
              + " names rejected), INTERVAL as its months, days and microseconds, and STRING;"
              + " prepare"
              + " consumes a set whether it succeeds or fails, and session close drops open sets");

  /**
   * Parameter value types no client surface can pass yet: structs, maps, unions, lists of other
   * leaf types than BOOL, INT64, DOUBLE and STRING, UINT128 (native's C API cannot bind one either)
   * and the other scalar types beyond BOOL, the integer widths up to INT128, DECIMAL, DOUBLE,
   * FLOAT, DATE, the five timestamp types, STRING, UUID and BLOB.
   */
  public static final SupportEntry CLIENT_PARAMETER_TYPES =
      placeholder("main", "ClientParameterTypes", "LBJ-main-client-parameter-types");

  /** Arrow export of a column whose logical type has no export mapping. */
  public static final SupportEntry ARROW_EXPORT_TYPE =
      placeholder("main", "ArrowExportType", "LBJ-main-arrow-export-type");

  /**
   * Input holding several statements, which native runs one after another, giving one result each.
   * A connection prepares and runs exactly one statement; the input is rejected after parsing and
   * before binding.
   */
  public static final SupportEntry MULTI_STATEMENT =
      placeholder("main", "MultiStatement", "LBJ-main-multi-statement");

  /**
   * The companion Python package {@code ladybug4j} embedding this jar's JVM. It is not a Java type,
   * so it is listed with the placeholders rather than the contract types.
   */
  public static final SupportEntry PYTHON_EMBEDDING =
      partial(
          "python",
          "Embedding",
          "LBJ-python-embedding",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "CPython 3.11 or newer on little-endian x86-64 Linux with a JDK 25 named by JAVA_HOME;"
              + " one in-process JVM per process started from the vendored jar with the published"
              + " JVM options and per-process log directory; one process memory limit, by default"
              + " 80% of the container-aware physical memory, split into the JVM heap, a fixed JVM"
              + " overhead, and the data budget of every database, checked before the JVM starts;"
              + " Database with worker count and codegen mode options, and memory_status,"
              + " catalog, and completions(text, cursor) as pyarrow tables, Connection with"
              + " execute (with an opt-in profile=True), explain(query, codegen) as text, and"
              + " interrupt (non-blocking cancel of its running queries from any thread), and"
              + " QueryResult with get_as_arrow, get_as_df, get_as_pl, get_profile of a profiled"
              + " result read to its end, and batch-by-batch read_next_batch over "
              + CapabilityLevel.A0.publishedName()
              + " zero-copy import of the exported result stream into pyarrow, closable from any"
              + " thread during a read; Java calls without the GIL and KeyboardInterrupt as"
              + " cancellation; pandas, polars, and Textual (tui) as optional extras; query"
              + " parameters as a mapping of str keys to None, bool, int (INT64, or INT128 beyond"
              + " the INT64 range), float (DOUBLE), decimal.Decimal (DECIMAL(p, s) by the Java"
              + " BigDecimal rule), str and datetime.date values, other value types failing with"
              + " the parameter-type"
              + " diagnostic");

  /** The {@code ladybug4j} console command of the Python package; listed like the embedding. */
  public static final SupportEntry PYTHON_CLI =
      partial(
          "python",
          "Cli",
          "LBJ-python-cli",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "ladybug4j console command: one-number memory sizing, worker count, codegen mode,"
              + " single-query -c/-f with table/csv/json/arrow output (node and relationship values"
              + " in the native one-line form in table and csv, as objects in json), minimal REPL,"
              + " --tui with"
              + " --max-rows, and the ladybug4j-tui console script with the same options;"
              + " --work-dir and --max-spill set the database's work directory and spill quota");

  /** The Textual terminal interface of the Python package, built on its public API only. */
  public static final SupportEntry PYTHON_TUI =
      partial(
          "python",
          "Tui",
          "LBJ-python-tui",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "Textual TUI with a Pygments-highlighted multi-statement Cypher editor, persisted"
              + " history, emacs-style keys, and debounced completion from Database.completions;"
              + " a schema browser from Database.catalog; Results, Explain (plan and codegen"
              + " report), Profile, and Memory tabs, with closing the shown result; an Arrow"
              + " batch results grid capped at a row limit, with node and relationship values in"
              + " the native one-line form recognized from their Arrow field metadata,"
              + " worker-thread execution with cancel, a status bar with timing, rows, and memory,"
              + " a context help line, and a key map");

  private MainContracts() {}

  /**
   * One entry per public contract type of the {@code main} packages and of the exported {@code api}
   * package (area {@code api}), in catalog order.
   */
  public static List<SupportEntry> contracts() {
    return List.of(
        DATABASE,
        DATABASE_OPTIONS,
        RESULT_FORMATS,
        QUERY_ADMISSION,
        PLAN_CACHE,
        NATIVE_STORAGE_PROVIDER,
        STORAGE_PROVIDERS,
        BYTE_SOURCES,
        FUNCTION_LIBRARIES,
        TEMPORAL_ADJACENCY_OPTIONS,
        CONNECTION,
        PREPARED_STATEMENT,
        QUERY_PARAMETERS,
        QUERY_RESULT,
        WRITE_PATH,
        DDL_EXECUTION,
        LAUNCHER,
        STARTUP_VALIDATOR,
        LADYBUG_SUPPORT_REGISTRY,
        SUPPORT_MATRIX,
        PLANNER_STATISTICS_COLLECTOR,
        CLIENT_SESSION,
        ARROW_EXPORT,
        ARROW_RESULTS,
        BOLT_RESULT_FORMAT,
        BOLT_CONNECTION,
        BOLT_AUTHENTICATOR,
        BOLT_COLUMN_TYPE,
        API_DATABASE,
        API_DATABASE_OPTIONS,
        API_SHARED_MEMORY_BUDGET,
        API_CONNECTION,
        API_PREPARED_STATEMENT,
        API_QUERY_RESULT,
        API_QUERY_PARAMETERS,
        CLIENT_EXCEPTION,
        CLIENT_ERROR_CODES);
  }

  /**
   * Every {@code main} support entry: the contracts, then the client placeholders, the Python
   * embedding, its console command, and its terminal interface.
   */
  public static List<SupportEntry> all() {
    List<SupportEntry> entries = new ArrayList<>(contracts());
    entries.add(CLIENT_PARAMETERS);
    entries.add(CLIENT_PARAMETER_TYPES);
    entries.add(ARROW_EXPORT_TYPE);
    entries.add(MULTI_STATEMENT);
    entries.add(PYTHON_EMBEDDING);
    entries.add(PYTHON_CLI);
    entries.add(PYTHON_TUI);
    return List.copyOf(entries);
  }
}
