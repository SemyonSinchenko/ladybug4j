package io.github.semyonsinchenko.ladybug4j.common.contract;

/**
 * The engine-wide default limits of Ladybug4j. Human-owned: edits need a maintainer update of
 * {@code contract.sha256}. Values and their former definition sites are recorded in {@code
 * fixtures/native-v49/provenance/contract-format-and-limits-native-facts.md}. Durations are milliseconds; options records build their {@code Duration}
 * defaults from them. Per-decoder input bounds (catalog, WAL, and index strings) stay next to their
 * decoders, because each protects one structure from hostile input.
 */
public final class Limits {

  // Vectors.

  /**
   * Execution vector and batch capacity, in rows; native {@code DEFAULT_VECTOR_CAPACITY}. Equal to,
   * but independent of, the format fact {@link NativeFormat#CHUNKED_NODE_GROUP_CAPACITY}.
   */
  public static final int DEFAULT_VECTOR_CAPACITY = 2048;

  /** Largest capacity of one vector layout, in rows. */
  public static final int MAX_VECTOR_CAPACITY = 1_000_000_000;

  /** Largest fixed value width of a vector layout, in bytes. */
  public static final int MAX_FIXED_BYTE_WIDTH = 64;

  /**
   * Largest root-to-leaf depth of a nested execution layout. A scalar layout has depth zero, and
   * each parent-to-child edge adds one level.
   */
  public static final int MAX_NESTING_DEPTH = 32;

  // Memory.

  /**
   * Default per-query memory limit, in bytes: unlimited, so the effective per-query limit is the
   * database budget. Native has no per-query cap; its buffer pool bounds memory.
   */
  public static final long DEFAULT_QUERY_MEMORY_BYTES = Long.MAX_VALUE;

  /** Largest credit a worker draws from its query governor at once, in bytes (1 MiB). */
  public static final long WORKER_CREDIT_CHUNK_BYTES = 1L << 20;

  /**
   * Default database memory budget as a percentage of physical memory; native {@code
   * DEFAULT_PHY_MEM_SIZE_RATIO_FOR_BM} ({@code 0.8}).
   */
  public static final int DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL = 80;

  /**
   * Smallest database memory budget a client may open a database with, in bytes (64 MiB). The jar
   * publishes it in the {@code main/client-limits} resource, so embedders can check it before a JVM
   * starts.
   */
  public static final long MIN_MEMORY_BUDGET_BYTES = 64L << 20;

  // Default memory pool shares, in percent of the database budget; they sum to 100.

  /** Share of the {@code PAGE_CACHE} pool. */
  public static final int PAGE_CACHE_SHARE_PERCENT = 40;

  /** Share of the {@code EXECUTION} pool. */
  public static final int EXECUTION_SHARE_PERCENT = 40;

  /** Share of the {@code CLIENT_RESULTS} pool. */
  public static final int CLIENT_RESULTS_SHARE_PERCENT = 10;

  /** Share of the {@code DERIVED} pool. */
  public static final int DERIVED_SHARE_PERCENT = 10;

  // Timeouts and waits, in milliseconds.

  /** Default query timeout (10 minutes). */
  public static final long QUERY_TIMEOUT_MILLIS = 600_000;

  /** Default worker stop deadline after cancellation, {@code joinTimeout} (30 seconds). */
  public static final long WORKER_STOP_TIMEOUT_MILLIS = 30_000;

  /** Default code generation compile timeout (30 seconds). */
  public static final long CODEGEN_COMPILE_TIMEOUT_MILLIS = 30_000;

  /** Default wait for the planner statistics lock (2 minutes). */
  public static final long STATISTICS_LOCK_WAIT_MILLIS = 120_000;

  /** Default wait for an index load (2 minutes). */
  public static final long INDEX_LOAD_WAIT_MILLIS = 120_000;

  /** Default wait for a memory reservation (30 seconds). */
  public static final long MEMORY_WAIT_TIMEOUT_MILLIS = 30_000;

  /** Interval at which a waiting task polls for cancellation and timeouts. */
  public static final long TASK_POLL_MILLIS = 20;

  private Limits() {}
}
