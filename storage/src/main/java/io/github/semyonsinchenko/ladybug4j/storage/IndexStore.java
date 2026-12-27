package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryEvictor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageEntry;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * The owning, lazy index store of one open database. Opening validates declarations and storage
 * geometry without reading any index page; each declared index gets one slot that loads a native
 * index or rebuilds from committed node scans on first use.
 *
 * <p>Lookups take a worker-local {@link IndexReadContext} from {@link
 * #newReadContext(MemoryGovernor)}, whose scratch the caller's governor admits. An equality lookup
 * on an index whose rebuild was denied is answered by scanning the key column ({@link
 * IndexScanLookup}, disclosed as {@code SCAN} in the context's metrics), with the offsets the index
 * would return. A lookup on any other index that is not served by an index structure (a
 * placeholder, an unsupported rebuild path, a failed load), and a range scan on a denied rebuild,
 * fail with the stable unsupported-feature diagnostic; they are never reported as a miss. Callers
 * that plan access paths consult {@link #descriptor} first, after {@link #retryDeniedRebuilds}.
 *
 * <p>Memory: every rebuilt index, including its scan scratch, is admitted through the store's
 * governor; in a database that is the {@code rebuilt indexes} holder of {@link MemoryPool#DERIVED}.
 * The store is that pool's {@link MemoryEvictor}: it releases unpinned rebuilt indexes, least
 * recently pinned first, and the next lookup rebuilds them. A read context pins every rebuilt index
 * it reads until it ends its window, so callers of the lookup methods end a window at least once
 * per batch; a long-open window keeps its indexes resident.
 *
 * <p>Lifetime: one store per open database ({@code EXECUTION_GLOBAL}); closing it is idempotent and
 * releases every unpinned rebuilt index and partial owner. A rebuilt index still pinned at close is
 * released by its last unpin, so its bytes stay on the store's holder until then. Native indexes
 * borrow the open {@link PageFile} and retain no page lease between calls. Concurrent callers
 * waiting for another worker's first load wait at most the load-wait timeout.
 */
public final class IndexStore implements MemoryEvictor, AutoCloseable {

  /** How long a caller waits for another worker's first load or rebuild of the same index. */
  static final Duration DEFAULT_LOAD_WAIT = Duration.ofMillis(Limits.INDEX_LOAD_WAIT_MILLIS);

  /**
   * How long after a denial a budget-denied rebuild may be retried. A retry runs a full rebuild
   * scan while a statement prepares, so one second bounds that cost to one attempt per index per
   * second under sustained pressure, while an index whose memory came back is usable again within a
   * second.
   */
  static final Duration DEFAULT_REBUILD_RETRY_BACKOFF = Duration.ofSeconds(1);

  private final PageFileSnapshot snapshot;
  private final PageFile file;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final IndexCapabilities capabilities;
  private final Runnable afterLoadReads;
  private final long backoffNanos;
  private final LongSupplier nanoClock;
  // Assigned once at the end of open() with immutable maps; never mutated afterwards.
  private volatile Map<Long, Map<String, IndexSlot>> byTable = Map.of();
  private volatile List<IndexSlot> slots = List.of();
  private volatile boolean closed;

  private IndexStore(
      PageFileSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities,
      Runnable afterLoadReads,
      Duration retryBackoff,
      LongSupplier nanoClock) {
    this.snapshot = snapshot;
    this.file = snapshot.file();
    this.governor = governor;
    this.scope = scope;
    this.capabilities = capabilities;
    this.afterLoadReads = afterLoadReads;
    this.backoffNanos = retryBackoff.toNanos();
    this.nanoClock = nanoClock;
  }

  /**
   * Opens the store with the shipped capability gates inside {@code snapshot}; every table must
   * read the snapshot's file. Lazy index loads read the same file without repeating the
   * pending-artifact check; each refuses a stale database before its first read and validates the
   * checkpoint fingerprint after its last read, so an index built from a changed file is never
   * published.
   */
  public static IndexStore open(
      PageFileSnapshot snapshot,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> tables,
      MemoryGovernor governor,
      MemoryScope scope) {
    return open(snapshot, catalog, metadata, tables, governor, scope, IndexCapabilities.defaults());
  }

  static IndexStore open(
      PageFileSnapshot snapshot,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> tables,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities) {
    return open(
        snapshot, catalog, metadata, tables, governor, scope, capabilities, DEFAULT_LOAD_WAIT);
  }

  static IndexStore open(
      PageFileSnapshot snapshot,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> tables,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities,
      Duration loadWait) {
    return open(
        snapshot, catalog, metadata, tables, governor, scope, capabilities, loadWait, () -> {});
  }

  /**
   * Opens the store; {@code afterLoadReads} runs after each lazy load's or rebuild's last read and
   * before its fingerprint validation, for tests that change the file at that point.
   */
  static IndexStore open(
      PageFileSnapshot snapshot,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> tables,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities,
      Duration loadWait,
      Runnable afterLoadReads) {
    return open(
        snapshot,
        catalog,
        metadata,
        tables,
        governor,
        scope,
        capabilities,
        loadWait,
        afterLoadReads,
        DEFAULT_REBUILD_RETRY_BACKOFF,
        System::nanoTime);
  }

  /**
   * Opens the store with the denied-rebuild back-off {@code retryBackoff} measured on {@code
   * nanoClock}, for tests that step the clock.
   */
  static IndexStore open(
      PageFileSnapshot snapshot,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> tables,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities,
      Duration loadWait,
      Runnable afterLoadReads,
      Duration retryBackoff,
      LongSupplier nanoClock) {
    if (retryBackoff == null || retryBackoff.isNegative() || nanoClock == null) {
      throw new IllegalArgumentException("retry back-off must be non-negative, with a clock");
    }
    if (loadWait == null || loadWait.isNegative() || loadWait.isZero()) {
      throw new IllegalArgumentException("load wait must be a positive duration");
    }
    if (snapshot == null
        || catalog == null
        || metadata == null
        || tables == null
        || governor == null
        || scope == null) {
      throw new IllegalArgumentException(
          "snapshot, catalog, metadata, tables, governor, and scope");
    }
    for (NodeTable table : tables.values()) {
      PageFileSnapshot.of(snapshot, table.file(), "index store over " + table.tableName());
    }
    IndexStore store =
        new IndexStore(
            snapshot, governor, scope, capabilities, afterLoadReads, retryBackoff, nanoClock);
    List<IndexDescriptor> descriptors = IndexMetadataReader.read(catalog, metadata, capabilities);
    Map<Long, LinkedHashMap<String, IndexSlot>> slotsByTable = new LinkedHashMap<>();
    List<IndexSlot> allSlots = new ArrayList<>();
    for (IndexDescriptor descriptor : descriptors) {
      NodeTable table = tables.get(descriptor.info().tableId());
      if (table == null) {
        throw new FormatException(
            "index "
                + descriptor.info().name()
                + " targets table "
                + Long.toUnsignedString(descriptor.info().tableId())
                + " not present in the open node tables");
      }
      store.validateStorageGeometry(descriptor);
      IndexSlot slot = new IndexSlot(store, descriptor, table, loadWait);
      slotsByTable
          .computeIfAbsent(descriptor.info().tableId(), ignored -> new LinkedHashMap<>())
          .put(descriptor.info().name(), slot);
      allSlots.add(slot);
    }
    Map<Long, Map<String, IndexSlot>> published = new LinkedHashMap<>();
    for (Map.Entry<Long, LinkedHashMap<String, IndexSlot>> entry : slotsByTable.entrySet()) {
      published.put(entry.getKey(), Collections.unmodifiableMap(entry.getValue()));
    }
    store.byTable = Collections.unmodifiableMap(published);
    store.slots = List.copyOf(allSlots);
    for (NodeTable table : tables.values()) {
      if (store.byTable.containsKey(table.tableId())) {
        table.attachIndexStore(store);
      }
    }
    return store;
  }

  /** The descriptor of one index, or {@code null} when the table declares no such name. */
  public IndexDescriptor descriptor(long tableId, String name) {
    IndexSlot slot = slot(tableId, name);
    return slot == null ? null : slot.descriptor();
  }

  /** Every descriptor of one table in declaration order; empty when the table has none. */
  public List<IndexDescriptor> descriptors(long tableId) {
    Map<String, IndexSlot> tableSlots = byTable.get(tableId);
    if (tableSlots == null) {
      return List.of();
    }
    List<IndexDescriptor> out = new ArrayList<>(tableSlots.size());
    for (IndexSlot slot : tableSlots.values()) {
      out.add(slot.descriptor());
    }
    return List.copyOf(out);
  }

  /** The access-path disclosure of one index, or {@code null} when it is absent. */
  public IndexDescriptor.IndexAccessPath accessPath(long tableId, String name) {
    IndexDescriptor descriptor = descriptor(tableId, name);
    return descriptor == null ? null : descriptor.accessPath();
  }

  /**
   * Loads or rebuilds one index on first use; {@code null} when the index is absent, a
   * declaration-level placeholder, or a SCAN-only fallback. The lookup methods still reject a
   * placeholder through the stable unsupported-feature diagnostic rather than treating it as a
   * miss.
   */
  public StorageIndex storageIndex(long tableId, String name) {
    IndexSlot slot = slot(tableId, name);
    return slot == null ? null : slot.get();
  }

  /**
   * A new worker-local read context whose scratch is admitted through the caller's {@code
   * governor}, so a query's lookups count against that query, never against the store's pool.
   */
  public IndexReadContext newReadContext(MemoryGovernor governor) {
    requireOpen();
    return new IndexReadContext(governor);
  }

  /**
   * Primary-key equality over one index; returns the visible offset or {@code -1} for a miss. A
   * denied rebuild answers by scanning the key column.
   *
   * @throws IllegalArgumentException if the table declares no such index
   * @throws UnsupportedFeatureException if the index is a placeholder or a SCAN fallback other than
   *     a denied rebuild
   */
  public long lookupPrimary(
      long tableId,
      String indexName,
      ValueVector keys,
      int position,
      StorageIndex.Visibility visibility,
      IndexReadContext context) {
    requireOpen();
    IndexSlot slot = requireSlot(tableId, indexName);
    OwnedIndex index = slot.lookupIndex(context);
    try {
      if (index == null && slot.scanLookups()) {
        return IndexScanLookup.lookupPrimary(
            snapshot,
            slot.descriptor().info(),
            slot.table(),
            scope,
            keys,
            position,
            visibility,
            context);
      }
      return requireIndex(slot, index).lookupPrimary(keys, position, visibility, context);
    } catch (FormatException corruption) {
      slot.fail(corruption);
      throw corruption;
    }
  }

  /**
   * Equality over one index: fills {@code out} with up to {@code maxResults} visible offsets and
   * returns the count (zero is a miss); {@link IndexReadContext#truncated()} reports a cut-off. A
   * denied rebuild answers by scanning the key column, in ascending offset order.
   *
   * @throws IllegalArgumentException if the table declares no such index
   * @throws UnsupportedFeatureException if the index is a placeholder or a SCAN fallback other than
   *     a denied rebuild
   */
  public int lookupAll(
      long tableId,
      String indexName,
      ValueVector keys,
      int position,
      long[] out,
      int maxResults,
      StorageIndex.Visibility visibility,
      IndexReadContext context) {
    requireOpen();
    HashIndex.IndexArguments.checkOutput(out, maxResults);
    IndexSlot slot = requireSlot(tableId, indexName);
    OwnedIndex index = slot.lookupIndex(context);
    try {
      if (index == null && slot.scanLookups()) {
        return IndexScanLookup.lookupAll(
            snapshot,
            slot.descriptor().info(),
            slot.table(),
            scope,
            keys,
            position,
            out,
            maxResults,
            visibility,
            context);
      }
      return requireIndex(slot, index)
          .lookupAll(keys, position, out, maxResults, visibility, context);
    } catch (FormatException corruption) {
      slot.fail(corruption);
      throw corruption;
    }
  }

  /**
   * Ordered range over one index: fills {@code out} with up to {@code maxResults} visible offsets
   * in key-then-offset order and returns the count; {@link IndexReadContext#truncated()} reports a
   * cut-off.
   *
   * @throws IllegalArgumentException if the table declares no such index
   * @throws UnsupportedFeatureException if the index has no range support, is a placeholder, or is
   *     a disclosed SCAN fallback; no index content is read
   */
  public int scanRange(
      long tableId,
      String indexName,
      ValueVector lowerBound,
      int lowerPosition,
      boolean lowerInclusive,
      ValueVector upperBound,
      int upperPosition,
      boolean upperInclusive,
      long[] out,
      int maxResults,
      StorageIndex.Visibility visibility,
      IndexReadContext context) {
    requireOpen();
    HashIndex.IndexArguments.checkOutput(out, maxResults);
    IndexSlot slot = requireSlot(tableId, indexName);
    slot.requireLookupSupported();
    if (!slot.descriptor().supportsRange()) {
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_INDEX,
          "index " + indexName + " has no range support; no index content is read");
    }
    StorageIndex index = pinnedIndex(slot, context);
    try {
      return index.scanRange(
          lowerBound,
          lowerPosition,
          lowerInclusive,
          upperBound,
          upperPosition,
          upperInclusive,
          out,
          maxResults,
          visibility,
          context);
    } catch (FormatException corruption) {
      slot.fail(corruption);
      throw corruption;
    }
  }

  /**
   * Retries the denied rebuilds of {@code tableId}'s indexes whose back-off has passed and whose
   * denied bytes are free in the store's pool; the planner's access-path read calls it before it
   * reads the descriptors. Never waits for a busy slot. A retry reads the table and reserves
   * rebuilt-index memory; every other slot is untouched.
   *
   * @return the number of retries that ran
   */
  public int retryDeniedRebuilds(long tableId) {
    if (closed) {
      return 0;
    }
    Map<String, IndexSlot> tableSlots = byTable.get(tableId);
    if (tableSlots == null) {
      return 0;
    }
    int retries = 0;
    for (IndexSlot slot : tableSlots.values()) {
      if (slot.retryIfDue()) {
        retries++;
      }
    }
    return retries;
  }

  /**
   * The bytes a rebuild could reserve now: the governor's remaining limit and the free budget, and
   * for an evictable pool such as {@code DERIVED} also its free share. Eviction is not counted.
   */
  long freeBytes() {
    MemoryManager.Holder holder = governor.holder();
    MemoryManager manager = holder.manager();
    MemoryPool pool = holder.pool();
    long free =
        Math.min(
            manager.budgetBytes() - manager.totalBytes(),
            governor.limitBytes() - governor.outstandingBytes());
    if (pool.evictable()) {
      free = Math.min(free, manager.shareBytes(pool) - manager.currentBytes(pool));
    }
    return Math.max(0, free);
  }

  /** The store's clock, in nanoseconds; the denied-rebuild back-off is measured on it. */
  long nanoTime() {
    return nanoClock.getAsLong();
  }

  /** The denied-rebuild back-off in nanoseconds. */
  long backoffNanos() {
    return backoffNanos;
  }

  /** Whether this store has been closed. */
  public boolean isClosed() {
    return closed;
  }

  /**
   * Releases unpinned rebuilt indexes of {@link MemoryPool#DERIVED}, least recently pinned first,
   * until at least {@code bytes} were released. Never waits: a slot whose load lock is busy, or
   * whose index is pinned or native, is skipped. Returns 0 once the store closed.
   *
   * @return exactly the bytes released from the store's governor
   */
  @Override
  public long evict(MemoryPool pool, long bytes) {
    if (pool != MemoryPool.DERIVED) {
      return 0;
    }
    return evictUnpinned(null, bytes);
  }

  /**
   * The eviction walk of {@link #evict} on behalf of {@code excluded}, whose rebuild was denied
   * while it holds its own load lock; other slots are only ever {@code tryLock}ed, so no lock-order
   * deadlock is possible.
   */
  long evictIdle(IndexSlot excluded, long bytes) {
    return evictUnpinned(excluded, bytes);
  }

  private long evictUnpinned(IndexSlot excluded, long bytes) {
    if (closed || bytes <= 0) {
      return 0;
    }
    // Pressure path only: the snapshot is bounded by the number of declared indexes.
    List<IndexSlot> owned = slots;
    IndexSlot[] candidates = new IndexSlot[owned.size()];
    long[] stamps = new long[owned.size()];
    int count = 0;
    for (IndexSlot slot : owned) {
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

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    RuntimeException first = null;
    List<IndexSlot> owned = slots;
    for (int i = owned.size() - 1; i >= 0; i--) {
      try {
        owned.get(i).close();
      } catch (RuntimeException failure) {
        if (first == null) {
          first = failure;
        } else {
          first.addSuppressed(failure);
        }
      }
    }
    if (first != null) {
      throw first;
    }
  }

  IndexSlot slot(long tableId, String name) {
    Map<String, IndexSlot> tableSlots = byTable.get(tableId);
    return tableSlots == null ? null : tableSlots.get(name);
  }

  private IndexSlot requireSlot(long tableId, String name) {
    IndexSlot slot = slot(tableId, name);
    if (slot == null) {
      throw new IllegalArgumentException(
          "table " + Long.toUnsignedString(tableId) + " declares no index " + name);
    }
    return slot;
  }

  /** The served index of {@code slot}, pinned for {@code context}'s window when it is rebuilt. */
  private static StorageIndex pinnedIndex(IndexSlot slot, IndexReadContext context) {
    return requireIndex(slot, slot.lookupIndex(context));
  }

  private static OwnedIndex requireIndex(IndexSlot slot, OwnedIndex index) {
    if (index == null) {
      IndexDescriptor descriptor = slot.descriptor();
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_INDEX,
          "index "
              + descriptor.info().name()
              + " is served by "
              + descriptor.effectiveMode()
              + ", not an index structure: "
              + descriptor.accessPath().reason());
    }
    return index;
  }

  private void requireOpen() {
    if (closed) {
      throw new FormatException("index store is closed");
    }
  }

  private void validateStorageGeometry(IndexDescriptor descriptor) {
    for (IndexStorageEntry entry : descriptor.storageEntries()) {
      PageRange range = entry.pageRange();
      if (!range.isAbsent() && range.endPageExclusive() > file.filePageCount()) {
        throw new FormatException(
            "index "
                + descriptor.info().name()
                + " storage entry "
                + entry.component()
                + " range "
                + range
                + " leaves the file's "
                + file.filePageCount()
                + " pages");
      }
    }
    if (descriptor.storageInfo() instanceof IndexStorageInfo.Art art && art.treeSize() > 0) {
      long end = (long) art.startPageIdx() + art.numPages();
      if (end > file.filePageCount()) {
        throw new FormatException(
            "index " + descriptor.info().name() + " ART tree range leaves the file");
      }
    }
  }

  MemoryGovernor governor() {
    return governor;
  }

  MemoryScope scope() {
    return scope;
  }

  IndexCapabilities capabilities() {
    return capabilities;
  }

  /** The read snapshot the store was opened in; lazy loads and rebuilds read inside it. */
  PageFileSnapshot snapshot() {
    return snapshot;
  }

  PageFile file() {
    return file;
  }

  /** The test seam run after a lazy load's last read; does nothing in production. */
  Runnable afterLoadReads() {
    return afterLoadReads;
  }
}
