package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryId;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.spi.IndexProbeContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeOffsetMask;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ProviderMemory;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A stored node table: the native {@link NodeTableSource}, holding the catalog snapshot's
 * property-to-column mapping and the validated checkpointed {@link NodeGroupCollection}, mirroring
 * the native {@code NodeTable} read path.
 *
 * <p>Open-time validation re-checks every scan-relevant metadata invariant — group identity,
 * chunked-group start row indexes, per-column chunk counts and segment sums, page ranges against
 * file geometry, and declared cardinality versus group rows — before any page is read, so corrupt
 * geometry fails deterministically without side effects. Scans project columns explicitly; the
 * internal-ID column synthesizes dense {@code (tableId, offset)} pairs from group geometry and
 * never reads a page.
 *
 * <p>LIST, ARRAY and MAP columns over decodable descendants scan through {@link ListColumn}, STRUCT
 * and UNION columns through {@link StructColumn}. CSR relationship groups, write columns and local
 * storage stay stable placeholders: opening a scan that requires them fails with the stable
 * unsupported-feature diagnostic before any read. The index surface delegates to the attached
 * {@link IndexStore} and leaves scans unchanged when no index is used.
 *
 * <p>Lifetime: one open database file ({@code EXECUTION_GLOBAL}); the table borrows the catalog
 * snapshot, the decoded storage metadata, and the database's page cache, and owns no buffers or
 * leases.
 */
public final class NodeTable implements NodeTableSource {

  /** The scope statement carried by CSR-read refusals from the node-table path. */
  public static final String CSR_READ_LIMIT =
      "relationship/CSR column reads go through storage.RelTable and storage.CsrGroup, not the "
          + "node-table path";

  private final String tableName;
  private final long tableId;
  private final String[] columnNames;
  private final LogicalTypeFrame[] columnTypes;
  private final NodeGroupCollection nodeGroups;
  private final long cardinality;
  private final BufferManager cache;
  private final int primaryKeyColumnId;
  private final StorageIndex.Visibility visibility = this::isVisible;
  private volatile IndexStore indexStore;

  private NodeTable(
      String tableName,
      long tableId,
      String[] columnNames,
      LogicalTypeFrame[] columnTypes,
      NodeGroupCollection nodeGroups,
      long cardinality,
      BufferManager cache,
      int primaryKeyColumnId) {
    this.tableName = tableName;
    this.tableId = tableId;
    this.columnNames = columnNames;
    this.columnTypes = columnTypes;
    this.nodeGroups = nodeGroups;
    this.cardinality = cardinality;
    this.cache = cache;
    this.primaryKeyColumnId = primaryKeyColumnId;
  }

  /**
   * Opens the node table named by the catalog entry over its decoded storage section, validating
   * the full scan geometry before any page read. The entry must be a node-table entry and the
   * storage section must carry the same table id. Scans read pages through {@code cache}.
   */
  public static NodeTable open(
      CatalogEntry entry, StorageMetadata.NodeTableStorage storage, BufferManager cache) {
    CatalogEntry.Payload payload = entry.payload();
    if (!(payload instanceof CatalogEntry.NodeTablePayload nodePayload)) {
      throw new FormatException("catalog entry " + entry.name() + " is not a node table entry");
    }
    if (nodePayload.storageFormatCode() != 0) {
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_TABLE,
          entry.name()
              + ": non-native node-table storage (format "
              + CatalogEntry.storageFormatName(nodePayload.storageFormatCode())
              + ") is not a native column read");
    }
    long tableId = entry.oid().value();
    if (storage.tableId() != tableId) {
      throw new FormatException(
          "catalog entry "
              + entry.name()
              + " has table id "
              + CatalogEntryId.ofUnsigned(tableId).toUnsignedString()
              + " but the storage section declares "
              + CatalogEntryId.ofUnsigned(storage.tableId()).toUnsignedString());
    }
    int columnCount = nodePayload.properties().definitions().size();
    String[] columnNames = new String[columnCount];
    LogicalTypeFrame[] columnTypes = new LogicalTypeFrame[columnCount];
    for (CatalogEntry.PropertyDefinition definition : nodePayload.properties().definitions()) {
      int columnId = nodePayload.properties().columnIdOf(definition.propertyId());
      if (columnId < 0 || columnId >= columnCount) {
        throw new FormatException(
            "catalog entry "
                + entry.name()
                + ": property "
                + definition.name()
                + " maps to column "
                + columnId
                + " outside the stored column count "
                + columnCount);
      }
      columnNames[columnId] = definition.name();
      columnTypes[columnId] = definition.type();
    }
    NodeGroupCollection nodeGroups =
        NodeGroupCollection.open(entry.name(), storage, columnCount, cache.file().filePageCount());
    int primaryKeyColumnId = findPrimaryKeyColumnId(entry.name(), nodePayload);
    return new NodeTable(
        entry.name(),
        tableId,
        columnNames,
        columnTypes,
        nodeGroups,
        storage.declaredCardinality(),
        cache,
        primaryKeyColumnId);
  }

  /** The catalog name of the table. */
  public String tableName() {
    return tableName;
  }

  /** The table's catalog identifier. */
  public long tableId() {
    return tableId;
  }

  /** The number of stored property columns (the internal-ID column is synthesized, not stored). */
  public int columnCount() {
    return columnNames.length;
  }

  /** The catalog name of one stored column. */
  public String columnName(int columnId) {
    return columnNames[columnId];
  }

  /** The logical type of one stored column. */
  public LogicalTypeFrame columnType(int columnId) {
    return columnTypes[columnId];
  }

  /**
   * The execution vector layout per output slot of a scan projecting {@code columnIds}, without
   * opening a scan; equal to {@link NodeTableScanState#vectorLayouts()} of such a scan.
   */
  public List<VectorLayout> scanVectorLayouts(int[] columnIds) {
    List<VectorLayout> layouts = new ArrayList<>(columnIds.length);
    for (int columnId : columnIds) {
      if (columnId == INTERNAL_ID_COLUMN_ID || columnId == UNREAD_ID_COLUMN_ID) {
        layouts.add(VectorLayout.internalId());
      } else if (columnId == ABSENT_COLUMN_ID) {
        layouts.add(null);
      } else {
        layouts.add(
            Column.layoutOf(columnType(columnId), tableName(), columnId, columnName(columnId)));
      }
    }
    return layouts;
  }

  /** The declared cardinality of the table. */
  public long cardinality() {
    return cardinality;
  }

  /**
   * The number of checkpointed node groups; node group {@code i} starts at offset {@code i *
   * NODE_GROUP_SIZE}.
   */
  public int numNodeGroups() {
    return nodeGroups.numGroups();
  }

  /**
   * The declared row count of one checkpointed node group, the per-group count morsel planning
   * needs (native {@code getNumTuplesInNodeGroup}).
   *
   * @throws IndexOutOfBoundsException for a group index outside {@code [0, numNodeGroups())}
   */
  public long numRowsInNodeGroup(int groupIndex) {
    return nodeGroups.groups().get(groupIndex).numRows();
  }

  /** The stored column ID of the table's primary key. */
  public int primaryKeyColumnId() {
    return primaryKeyColumnId;
  }

  /**
   * Whether the table-local node offset is inside a checkpointed group and committed-visible.
   * Out-of-range offsets are not visible here; index readers check cardinality separately so a
   * corrupt index offset is an error rather than a silently hidden row.
   */
  public boolean isVisible(long offset) {
    return offset >= 0 && offset < cardinality && nodeGroups.isVisible(offset);
  }

  /** The index descriptors attached by {@link IndexStore}, in declaration order. */
  public List<IndexDescriptor> indexDescriptors() {
    return indexStore == null ? List.of() : indexStore.descriptors(tableId);
  }

  /**
   * Retries this table's denied index rebuilds that are due ({@link
   * IndexStore#retryDeniedRebuilds}); the planner's access-path read calls it before reading the
   * descriptors. Does nothing without an attached index store.
   *
   * @return the number of retries that ran
   */
  public int retryDeniedIndexRebuilds() {
    IndexStore store = indexStore;
    return store == null ? 0 : store.retryDeniedRebuilds(tableId);
  }

  /** The descriptor of one named index, or {@code null} when this table declares no such index. */
  public IndexDescriptor indexDescriptor(String name) {
    return indexStore == null ? null : indexStore.descriptor(tableId, name);
  }

  /**
   * The loaded storage index for one name, loading/rebuilding it lazily; {@code null} if absent.
   */
  public StorageIndex storageIndex(String name) {
    return indexStore == null ? null : indexStore.storageIndex(tableId, name);
  }

  /**
   * A new worker-local index read context whose scratch {@code governor} admits; see {@link
   * IndexStore#newReadContext(MemoryGovernor)}.
   */
  public IndexReadContext newIndexReadContext(MemoryGovernor governor) {
    return requireIndexStore().newReadContext(governor);
  }

  /**
   * Looks up the primary key through the {@code _PK} index and returns its visible row offset, or
   * {@code -1} for a miss. Fails with the stable unsupported-feature diagnostic, never a miss, when
   * the index is not served by an index structure.
   */
  public long lookupPrimaryKey(ValueVector keys, int position, IndexReadContext context) {
    return requireIndexStore().lookupPrimary(tableId, "_PK", keys, position, visibility, context);
  }

  /**
   * Looks up every visible row offset for a secondary key, returning the filled count; {@link
   * IndexReadContext#truncated()} reports a cap cut-off.
   */
  public int lookupSecondary(
      String indexName,
      ValueVector keys,
      int position,
      long[] out,
      int maxResults,
      IndexReadContext context) {
    return requireIndexStore()
        .lookupAll(tableId, indexName, keys, position, out, maxResults, visibility, context);
  }

  /**
   * Scans a secondary ordered range in key-then-offset order, returning the filled count; {@link
   * IndexReadContext#truncated()} reports a cap cut-off.
   */
  public int scanSecondaryRange(
      String indexName,
      ValueVector lowerBound,
      int lowerPosition,
      boolean lowerInclusive,
      ValueVector upperBound,
      int upperPosition,
      boolean upperInclusive,
      long[] out,
      int maxResults,
      IndexReadContext context) {
    return requireIndexStore()
        .scanRange(
            tableId,
            indexName,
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
  }

  private IndexStore requireIndexStore() {
    IndexStore store = indexStore;
    if (store == null) {
      throw new IllegalStateException(tableName + " has no attached IndexStore");
    }
    return store;
  }

  void attachIndexStore(IndexStore store) {
    if (indexStore != null && indexStore != store) {
      throw new IllegalStateException(tableName + " is already attached to another IndexStore");
    }
    indexStore = store;
  }

  private static int findPrimaryKeyColumnId(
      String tableName, CatalogEntry.NodeTablePayload payload) {
    String folded = CatalogNames.fold(payload.primaryKeyName());
    for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
      if (CatalogNames.fold(definition.name()).equals(folded)) {
        int columnId = payload.properties().columnIdOf(definition.propertyId());
        if (columnId < 0) {
          break;
        }
        return columnId;
      }
    }
    throw new FormatException(
        tableName + " primary key " + payload.primaryKeyName() + " has no stored column");
  }

  /** The checkpointed node groups in ID order. */
  NodeGroupCollection nodeGroups() {
    return nodeGroups;
  }

  /** The page file this table reads. */
  PageFile file() {
    return cache.file();
  }

  /** The page cache this table reads through. */
  BufferManager cache() {
    return cache;
  }

  /**
   * Opens a scan over {@code columnIds} in output order inside {@code snapshot}, which must have
   * been acquired on this table's file. A column id is either a stored column ({@code
   * 0..columnCount-1}), {@link #INTERNAL_ID_COLUMN_ID}, or {@link #UNREAD_ID_COLUMN_ID}; duplicates
   * and unknown ids fail before any page read. {@code predicates} attaches an optional {@link
   * ColumnPredicateSet} to an output slot (keyed by slot, not column id); {@code semiMask} and
   * {@code rowFilter} (scan predicates, {@link ScanRowFilter}) may be {@code null}. The scan
   * state's staging page and decode scratch are allocated through {@code governor} and registered
   * in {@code scope}; the caller closes the returned state.
   */
  public NodeTableScanState scan(
      ReadSnapshot snapshot,
      List<Integer> columnIds,
      Map<Integer, ColumnPredicateSet> predicates,
      SemiMask semiMask,
      ScanRowFilter rowFilter,
      MemoryGovernor governor,
      MemoryScope scope) {
    return scan(snapshot, columnIds, predicates, semiMask, rowFilter, governor, scope, 0);
  }

  /** The chunked node groups evaluate an active row filter in stages before the rest decodes. */
  @Override
  public boolean appliesRowFilter() {
    return true;
  }

  /**
   * {@link #scan(ReadSnapshot, List, Map, SemiMask, ScanRowFilter, MemoryGovernor, MemoryScope)}
   * with an explicit page pin capacity; {@code 0} selects the default sizing from the projection.
   */
  NodeTableScanState scan(
      ReadSnapshot snapshot,
      List<Integer> columnIds,
      Map<Integer, ColumnPredicateSet> predicates,
      SemiMask semiMask,
      ScanRowFilter rowFilter,
      MemoryGovernor governor,
      MemoryScope scope,
      int pinCapacity) {
    if (snapshot == null || governor == null || scope == null) {
      throw new IllegalArgumentException("snapshot, governor, and scope");
    }
    PageFileSnapshot.of(snapshot, cache.file(), tableName);
    if (columnIds.isEmpty()) {
      throw new FormatException(tableName + ": a scan must project at least one column");
    }
    int storedColumns = columnNames.length;
    int[] ids = new int[columnIds.size()];
    ColumnPredicateSet[] predicateSets = new ColumnPredicateSet[columnIds.size()];
    java.util.Set<Integer> seenIds = java.util.HashSet.newHashSet(ids.length);
    for (int slot = 0; slot < ids.length; slot++) {
      int columnId = columnIds.get(slot);
      if (columnId != ABSENT_COLUMN_ID && !seenIds.add(columnId)) {
        throw new FormatException(tableName + ": projection repeats column " + columnId);
      }
      if (columnId == INTERNAL_ID_COLUMN_ID
          || columnId == UNREAD_ID_COLUMN_ID
          || columnId == ABSENT_COLUMN_ID) {
        ids[slot] = columnId;
      } else if (columnId >= 0 && columnId < storedColumns) {
        ids[slot] = columnId;
      } else {
        throw new FormatException(
            tableName
                + ": projection names column "
                + columnId
                + " outside 0.."
                + (storedColumns - 1)
                + " or the internal-ID sentinel");
      }
      ColumnPredicateSet set =
          predicates == null
              ? ColumnPredicateSet.EMPTY
              : predicates.getOrDefault(slot, ColumnPredicateSet.EMPTY);
      if (!set.isEmpty()
          && (columnId == INTERNAL_ID_COLUMN_ID || columnId == UNREAD_ID_COLUMN_ID)) {
        throw new FormatException(
            tableName + ": the internal-ID column takes no pushed predicates");
      }
      if (!set.isEmpty() && columnId == ABSENT_COLUMN_ID) {
        throw new FormatException(tableName + ": an absent column takes no pushed predicates");
      }
      predicateSets[slot] = set;
    }
    NodeGroupScanState groupState =
        new NodeGroupScanState(
            tableName, tableId, columnNames, columnTypes, ids, predicateSets, semiMask, rowFilter);
    return new NodeTableScanState(this, groupState, cache, governor, scope, pinCapacity);
  }

  /** Convenience overload: a full-table scan of the given columns without predicates or mask. */
  public NodeTableScanState scan(
      ReadSnapshot snapshot, List<Integer> columnIds, MemoryGovernor governor, MemoryScope scope) {
    return scan(snapshot, columnIds, Map.of(), null, null, governor, scope);
  }

  // The storage SPI: the engine lends its own memory and masks, unwrapped once per call; probe
  // contexts are this table's own.

  @Override
  public IndexProbeContext newIndexReadContext(ProviderMemory memory) {
    return newIndexReadContext(GovernedMemory.of(memory).governor());
  }

  @Override
  public long lookupPrimaryKey(ValueVector keys, int position, IndexProbeContext context) {
    return lookupPrimaryKey(keys, position, IndexReadContext.of(context));
  }

  @Override
  public int lookupSecondary(
      String indexName,
      ValueVector keys,
      int position,
      long[] out,
      int maxResults,
      IndexProbeContext context) {
    return lookupSecondary(
        indexName, keys, position, out, maxResults, IndexReadContext.of(context));
  }

  @Override
  public NodeTableScanState scan(
      ReadSnapshot snapshot,
      List<Integer> columnIds,
      Map<Integer, ColumnPredicateSet> predicates,
      NodeOffsetMask semiMask,
      ScanRowFilter rowFilter,
      ProviderMemory memory) {
    GovernedMemory governed = GovernedMemory.of(memory);
    return scan(
        snapshot,
        columnIds,
        predicates,
        SemiMask.of(semiMask),
        rowFilter,
        governed.governor(),
        governed.scope());
  }
}
