package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The owning, lazy index store of one open database. Opening validates declarations and storage
 * geometry without reading any index page; each declared index gets one slot that loads a native
 * index or rebuilds from committed node scans on first use.
 *
 * <p>Lookups take a worker-local {@link IndexReadContext} from {@link #newReadContext()}. A lookup
 * on an index that is not served by an index structure (a placeholder, or a disclosed SCAN fallback
 * such as a denied rebuild) fails with the stable unsupported-feature diagnostic; it is never
 * reported as a miss. Callers that plan access paths consult {@link #descriptor} first.
 *
 * <p>Lifetime: one store per open database ({@code EXECUTION_GLOBAL}); closing it is idempotent and
 * releases every rebuilt index and partial owner. Native indexes borrow the open {@link PageFile}
 * and retain no page lease between calls. Concurrent callers waiting for another worker's first
 * load wait at most the load-wait timeout.
 */
public final class IndexStore implements AutoCloseable {

  /** How long a caller waits for another worker's first load or rebuild of the same index. */
  static final Duration DEFAULT_LOAD_WAIT = Duration.ofMillis(Limits.INDEX_LOAD_WAIT_MILLIS);

  private final ReadSnapshot snapshot;
  private final PageFile file;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final IndexCapabilities capabilities;
  // Assigned once at the end of open() with immutable maps; never mutated afterwards.
  private volatile Map<Long, Map<String, IndexSlot>> byTable = Map.of();
  private volatile List<IndexSlot> slots = List.of();
  private volatile boolean closed;

  private IndexStore(
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities) {
    this.snapshot = snapshot;
    this.file = snapshot.file();
    this.governor = governor;
    this.scope = scope;
    this.capabilities = capabilities;
  }

  /**
   * Opens the store with the shipped capability gates inside {@code snapshot}; every table must
   * read the snapshot's file. Lazy index loads read the same file without repeating the
   * pending-artifact check.
   */
  public static IndexStore open(
      ReadSnapshot snapshot,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> tables,
      MemoryGovernor governor,
      MemoryScope scope) {
    return open(snapshot, catalog, metadata, tables, governor, scope, IndexCapabilities.defaults());
  }

  static IndexStore open(
      ReadSnapshot snapshot,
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
      ReadSnapshot snapshot,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> tables,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities,
      Duration loadWait) {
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
      snapshot.requireFile(table.file(), "index store over " + table.tableName());
    }
    IndexStore store = new IndexStore(snapshot, governor, scope, capabilities);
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

  /** A new worker-local read context whose scratch is admitted through this store's governor. */
  public IndexReadContext newReadContext() {
    requireOpen();
    return new IndexReadContext(governor);
  }

  /**
   * Primary-key equality over one index; returns the visible offset or {@code -1} for a miss.
   *
   * @throws IllegalArgumentException if the table declares no such index
   * @throws UnsupportedFeatureException if the index is a placeholder or a disclosed SCAN fallback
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
    StorageIndex index = requireIndex(slot);
    try {
      return index.lookupPrimary(keys, position, visibility, context);
    } catch (FormatException corruption) {
      slot.fail(corruption);
      throw corruption;
    }
  }

  /**
   * Equality over one index: fills {@code out} with up to {@code maxResults} visible offsets and
   * returns the count (zero is a miss); {@link IndexReadContext#truncated()} reports a cut-off.
   *
   * @throws IllegalArgumentException if the table declares no such index
   * @throws UnsupportedFeatureException if the index is a placeholder or a disclosed SCAN fallback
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
    StorageIndex index = requireIndex(slot);
    try {
      return index.lookupAll(keys, position, out, maxResults, visibility, context);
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
    StorageIndex index = requireIndex(slot);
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

  private static StorageIndex requireIndex(IndexSlot slot) {
    StorageIndex index = slot.lookupIndex();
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
  ReadSnapshot snapshot() {
    return snapshot;
  }

  PageFile file() {
    return file;
  }
}
