package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The owning, lazy index store of one open database. Opening validates declarations and storage
 * geometry without reading any index page; each declared index gets one slot that loads a native
 * index or rebuilds from committed node scans on first use.
 *
 * <p>Lifetime: one store per open database ({@code EXECUTION_GLOBAL}); closing it is idempotent and
 * releases every rebuilt index and partial owner. Native indexes borrow the open {@link PageFile}
 * and retain no page lease between calls.
 */
public final class IndexStore implements AutoCloseable {

  private final PageFile file;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final IndexCapabilities capabilities;
  private final Map<Long, LinkedHashMap<String, IndexSlot>> byTable = new LinkedHashMap<>();
  private final List<IndexSlot> slots = new ArrayList<>();
  private volatile boolean closed;

  private IndexStore(
      PageFile file, MemoryGovernor governor, MemoryScope scope, IndexCapabilities capabilities) {
    this.file = file;
    this.governor = governor;
    this.scope = scope;
    this.capabilities = capabilities;
  }

  /** Opens the store with the shipped capability gates. */
  public static IndexStore open(
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> tables,
      PageFile file,
      MemoryGovernor governor,
      MemoryScope scope) {
    return open(catalog, metadata, tables, file, governor, scope, IndexCapabilities.defaults());
  }

  static IndexStore open(
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> tables,
      PageFile file,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities) {
    if (catalog == null
        || metadata == null
        || tables == null
        || file == null
        || governor == null
        || scope == null) {
      throw new IllegalArgumentException("catalog, metadata, tables, file, governor, and scope");
    }
    PendingWalArtifacts.requireClean(file.path());
    IndexStore store = new IndexStore(file, governor, scope, capabilities);
    List<IndexDescriptor> descriptors = IndexMetadataReader.read(catalog, metadata, capabilities);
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
      IndexSlot slot = new IndexSlot(store, descriptor, table);
      store
          .byTable
          .computeIfAbsent(descriptor.info().tableId(), ignored -> new LinkedHashMap<>())
          .put(descriptor.info().name(), slot);
      store.slots.add(slot);
    }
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
    LinkedHashMap<String, IndexSlot> tableSlots = byTable.get(tableId);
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

  /** Primary-key equality over a table's {@code _PK} index. */
  public long lookupPrimary(
      long tableId,
      String indexName,
      ValueVector keys,
      int position,
      StorageIndex.Visibility visibility) {
    requireOpen();
    IndexSlot slot = slot(tableId, indexName);
    if (slot == null) {
      return -1;
    }
    StorageIndex index = slot.lookupIndex();
    if (index == null) {
      return -1;
    }
    try {
      return index.lookupPrimary(keys, position, visibility);
    } catch (FormatException | IndexCancellation.IndexCancelledException failure) {
      slot.fail(failure);
      throw failure;
    }
  }

  /** Secondary equality over one named index. */
  public int lookupAll(
      long tableId,
      String indexName,
      ValueVector keys,
      int position,
      long[] out,
      int maxResults,
      StorageIndex.Visibility visibility) {
    requireOpen();
    HashIndex.IndexArguments.checkOutput(out, maxResults);
    IndexSlot slot = slot(tableId, indexName);
    if (slot == null) {
      return -1;
    }
    StorageIndex index = slot.lookupIndex();
    if (index == null) {
      return -1;
    }
    try {
      return index.lookupAll(keys, position, out, maxResults, visibility);
    } catch (FormatException | IndexCancellation.IndexCancelledException failure) {
      slot.fail(failure);
      throw failure;
    }
  }

  /** Ordered range over one named index. */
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
      StorageIndex.Visibility visibility) {
    requireOpen();
    HashIndex.IndexArguments.checkOutput(out, maxResults);
    IndexSlot slot = slot(tableId, indexName);
    if (slot == null) {
      return -1;
    }
    slot.requireLookupSupported();
    if (!slot.descriptor().supportsRange()) {
      return -1;
    }
    StorageIndex index = slot.lookupIndex();
    if (index == null) {
      return -1;
    }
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
          visibility);
    } catch (FormatException | IndexCancellation.IndexCancelledException failure) {
      slot.fail(failure);
      throw failure;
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
    for (int i = slots.size() - 1; i >= 0; i--) {
      slots.get(i).close();
    }
    slots.clear();
    byTable.clear();
  }

  private IndexSlot slot(long tableId, String name) {
    LinkedHashMap<String, IndexSlot> tableSlots = byTable.get(tableId);
    return tableSlots == null ? null : tableSlots.get(name);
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

  PageFile file() {
    return file;
  }
}
