package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryEvictor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The temporal adjacencies of one open database: one lazy {@link TemporalAdjacencySlot} per {@link
 * TemporalAdjacencyKey}, created on the first request for the key. A request attaches the resident
 * structure to the caller's {@link TemporalAdjacencyWindow} pinned, builds it on the caller's
 * thread when it is unbuilt, or records why the caller reads every edge; it never waits and never
 * fails the query for a missing structure. A native-format failure of the build propagates.
 *
 * <p>Memory: every structure and its build scratch are admitted through the store's governor, in a
 * database the {@code temporal adjacency} holder of {@link MemoryPool#DERIVED}. The store is a
 * {@code DERIVED} {@link MemoryEvictor}: it releases unpinned structures, least recently pinned
 * first, and the next request rebuilds them.
 *
 * <p>Lifetime: one store per open database ({@code EXECUTION_GLOBAL}); closing it is idempotent,
 * releases every unpinned structure, and lets the last unpin release a pinned one. A store opened
 * disabled (temporal adjacency {@code OFF}) builds nothing and answers {@link #SCAN_OFF}.
 */
public final class TemporalAdjacencyStore implements MemoryEvictor, AutoCloseable {

  /** The access path of a request on a disabled store. */
  public static final String SCAN_OFF = "SCAN(off)";

  /** The access path of a request on a closed store. */
  public static final String SCAN_CLOSED = "SCAN(store closed)";

  /**
   * The state of one slot, for disclosure and tests.
   *
   * @param state {@code UNBUILT}, {@code BUILDING}, {@code RESIDENT}, {@code FAILED} or {@code
   *     CLOSED}
   * @param reason why the structure is resident ({@code built on first use}, {@code rebuilt after
   *     eviction}) or the {@code SCAN(...)} access path of a failed slot; empty when unbuilt
   * @param bytes the governor bytes of the resident structure; 0 otherwise
   * @param builds successful builds so far
   * @param evictions evictions so far
   * @param lastBuildNanos the duration of the last successful build
   */
  public record SlotStatus(
      TemporalAdjacencyKey key,
      String state,
      String reason,
      long bytes,
      long builds,
      long evictions,
      long lastBuildNanos) {}

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final boolean enabled;
  private final ConcurrentHashMap<TemporalAdjacencyKey, TemporalAdjacencySlot> slots =
      new ConcurrentHashMap<>();
  private volatile boolean closed;

  /**
   * A store whose structures lease from {@code governor} and whose builds stop when {@code scope}
   * (the database scope) closes; {@code enabled} false answers {@link #SCAN_OFF} to every request.
   */
  public TemporalAdjacencyStore(MemoryGovernor governor, MemoryScope scope, boolean enabled) {
    if (governor == null || scope == null) {
      throw new IllegalArgumentException("governor and scope");
    }
    this.governor = governor;
    this.scope = scope;
    this.enabled = enabled;
  }

  /** Whether the store builds structures at all. */
  public boolean enabled() {
    return enabled;
  }

  /**
   * The width in bytes of the physical value a temporal adjacency orders {@code type} by: 8 for
   * {@code INT64} and every timestamp type, 4 for {@code INT32} and {@code DATE} (widened to {@code
   * long}); 0 for every other type, which no temporal adjacency supports.
   */
  public static int valueWidth(LogicalTypeFrame type) {
    return valueWidth(type.type().id());
  }

  /** {@link #valueWidth(LogicalTypeFrame)} by logical type. */
  public static int valueWidth(LogicalTypeId type) {
    return switch (type) {
      case INT64, TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ -> 8;
      case INT32, DATE -> 4;
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          SERIAL,
          BOOL,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          DECIMAL,
          INTERNAL_ID,
          UINT128,
          STRING,
          BLOB,
          LIST,
          ARRAY,
          STRUCT,
          MAP,
          UNION,
          POINTER,
          UUID,
          JSON ->
          0;
    };
  }

  /** Whether a temporal adjacency can order by a column of {@code type}. */
  public static boolean supports(LogicalTypeFrame type) {
    return valueWidth(type) != 0;
  }

  /**
   * Attaches the structure of {@code key} over {@code source} to {@code window}, pinned until the
   * window's release; builds it inside {@code snapshot} on this thread when it is unbuilt, checking
   * {@code cancellation} (the calling query's check, which throws to cancel) every 4,096 bound
   * nodes. Otherwise records in {@link TemporalAdjacencyWindow#accessPath()} why the window reads
   * every edge. Releases whatever the window held first.
   *
   * @throws IllegalArgumentException if {@code source} is not the key's table or does not store its
   *     direction
   * @throws io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException if the build
   *     finds the native adjacency malformed
   */
  public void attach(
      TemporalAdjacencyKey key,
      RelTableSource source,
      ReadSnapshot snapshot,
      Runnable cancellation,
      TemporalAdjacencyWindow window) {
    window.release();
    if (source.relTableId() != key.relTableId() || !source.stores(key.direction())) {
      throw new IllegalArgumentException(
          "temporal adjacency " + key + " does not belong to " + source.tableName());
    }
    if (!enabled) {
      window.fallBack(SCAN_OFF, 0);
      return;
    }
    if (closed || scope.isClosed()) {
      window.fallBack(SCAN_CLOSED, 0);
      return;
    }
    LogicalTypeFrame type = source.columnType(key.propertyColumnId());
    if (!supports(type)) {
      window.fallBack("SCAN(unsupported property type " + type + ")", 0);
      return;
    }
    slot(key).attach(source, snapshot, cancellation, window);
  }

  /**
   * Builds the structure of {@code key} now unless it is resident, as an eager open does, and
   * returns the access path a request would see: {@link TemporalAdjacencyWindow#REBUILT} or the
   * {@code SCAN(...)} reason.
   */
  public String build(
      TemporalAdjacencyKey key,
      RelTableSource source,
      ReadSnapshot snapshot,
      Runnable cancellation) {
    try (TemporalAdjacencyWindow window =
        new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL)) {
      attach(key, source, snapshot, cancellation, window);
      return window.accessPath();
    }
  }

  /** The state of the slot of {@code key}, or {@code null} when no request created it yet. */
  public SlotStatus status(TemporalAdjacencyKey key) {
    TemporalAdjacencySlot slot = slots.get(key);
    return slot == null ? null : slot.status();
  }

  /**
   * Releases unpinned structures of {@link MemoryPool#DERIVED}, least recently pinned first, until
   * at least {@code bytes} were released; never waits. Returns 0 once the store closed.
   *
   * @return exactly the bytes released from the store's governor
   */
  @Override
  public long evict(MemoryPool pool, long bytes) {
    if (pool != MemoryPool.DERIVED) {
      return 0;
    }
    return evictIdle(null, bytes);
  }

  /** The eviction walk of {@link #evict} on behalf of {@code excluded}, whose build was denied. */
  long evictIdle(TemporalAdjacencySlot excluded, long bytes) {
    if (closed || bytes <= 0) {
      return 0;
    }
    // Pressure path only: bounded by the number of requested keys.
    List<TemporalAdjacencySlot> owned = new ArrayList<>(slots.values());
    TemporalAdjacencySlot[] candidates = new TemporalAdjacencySlot[owned.size()];
    long[] stamps = new long[owned.size()];
    int count = 0;
    for (TemporalAdjacencySlot slot : owned) {
      long stamp = slot == excluded ? -1 : slot.evictionStamp();
      if (stamp < 0) {
        continue;
      }
      int at = count++;
      while (at > 0 && stamps[at - 1] > stamp) {
        candidates[at] = candidates[at - 1];
        stamps[at] = stamps[at - 1];
        at--;
      }
      candidates[at] = slot;
      stamps[at] = stamp;
    }
    long released = 0;
    for (int i = 0; i < count && released < bytes; i++) {
      released += candidates[i].tryEvict();
    }
    return released;
  }

  /** Whether this store has been closed. */
  public boolean isClosed() {
    return closed;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (TemporalAdjacencySlot slot : slots.values()) {
      slot.close();
    }
  }

  private TemporalAdjacencySlot slot(TemporalAdjacencyKey key) {
    TemporalAdjacencySlot slot = slots.get(key);
    if (slot != null) {
      return slot;
    }
    TemporalAdjacencySlot created = new TemporalAdjacencySlot(this, key);
    TemporalAdjacencySlot raced = slots.putIfAbsent(key, created);
    if (raced != null) {
      return raced;
    }
    if (closed) {
      // A close that ran before this slot existed never closes it.
      created.close();
    }
    return created;
  }

  /** The slot of {@code key} without creating it; for tests. */
  TemporalAdjacencySlot existingSlot(TemporalAdjacencyKey key) {
    return slots.get(key);
  }

  MemoryGovernor governor() {
    return governor;
  }

  MemoryScope scope() {
    return scope;
  }
}
