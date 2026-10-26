package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.PrimaryKeyIndex;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.planner.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.DatabaseHeader;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.PlannerTableStatistics;
import io.github.semyonsinchenko.ladybug4j.storage.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.RelTable;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Translates native storage statistics into the optimizer's {@link PlannerStatistics} (design D1,
 * D9), the one place that sees both the storage and the optimizer module. Statistics of a table are
 * computed on its first request and cached for the life of the storage handles: the database is
 * read-only, so they never go stale within one open file. The snapshot tag is the opened database's
 * identity.
 *
 * <p>Node tables report their persisted cardinality, per-property HyperLogLog distinct-value
 * estimates, and primary-key index mode read from the index descriptors without loading or
 * rebuilding an index. Relationship groups report per-direction row counts, active bound nodes, and
 * maximum degrees from CSR headers, summed over their inner tables. Every value is native.
 *
 * <p>Ownership: the collector borrows the open file, catalog, metadata, tables, governor, and scope
 * of its owner, which must outlive it. Collection holds no lease, pin, or buffer after it returns;
 * a failed or cancelled collection publishes nothing. Collection is serialized; the returned
 * snapshots are immutable and shareable.
 */
public final class PlannerStatisticsCollector {

  private final PageFile file;
  private final Catalog catalog;
  private final Map<Long, StorageMetadata.NodeTableStorage> nodeStorage = new HashMap<>();
  private final Map<Long, NodeTable> nodeTables;
  private final Map<Long, RelGroup> relGroups;
  private final long snapshotId;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final Map<Long, NodeTableStatistics> nodeCache = new HashMap<>();
  private final Map<Long, RelGroupStatistics> relCache = new HashMap<>();
  private int directionPasses;

  /**
   * A collector over open storage handles; {@code nodeTables} must have their index store attached,
   * and {@code relGroups} are keyed by catalog group ID.
   */
  public PlannerStatisticsCollector(
      PageFile file,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> nodeTables,
      Map<Long, RelGroup> relGroups,
      long snapshotId,
      MemoryGovernor governor,
      MemoryScope scope) {
    this.file = Objects.requireNonNull(file, "file");
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    for (StorageMetadata.NodeTableStorage storage : metadata.nodeTables()) {
      nodeStorage.put(storage.tableId(), storage);
    }
    this.nodeTables = Map.copyOf(nodeTables);
    this.relGroups = Map.copyOf(relGroups);
    this.snapshotId = snapshotId;
    this.governor = Objects.requireNonNull(governor, "governor");
    this.scope = Objects.requireNonNull(scope, "scope");
  }

  /** The snapshot tag of a database: its native database ID folded into 64 bits. */
  public static long snapshotIdOf(DatabaseHeader header) {
    UUID id = UUID.fromString(header.databaseIdString());
    return id.getMostSignificantBits() ^ id.getLeastSignificantBits();
  }

  public long snapshotId() {
    return snapshotId;
  }

  /**
   * The statistics of every table {@code statement}'s query graphs bind, computing those not
   * collected yet.
   *
   * @throws java.util.concurrent.CancellationException when the scope closes or the thread is
   *     interrupted while degrees are read; nothing is published
   * @throws io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException for malformed
   *     statistics or CSR headers
   */
  public synchronized PlannerStatistics collect(BoundStatement statement) {
    TreeSet<Long> nodeIds = new TreeSet<>();
    TreeSet<Long> groupIds = new TreeSet<>();
    BoundRegularQuery query =
        switch (statement) {
          case BoundRegularQuery regular -> regular;
        };
    for (NormalizedSingleQuery single : query.singleQueries()) {
      for (NormalizedQueryPart part : single.queryParts()) {
        for (BoundMatchClause clause : part.readingClauses()) {
          for (QueryGraph graph : clause.collection().graphs()) {
            for (NodeExpression node : graph.nodes()) {
              for (PropertyInfo info : node.internalId().infos()) {
                nodeIds.add(info.tableId());
              }
            }
            for (RelExpression rel : graph.rels()) {
              for (PropertyInfo info : rel.internalId().infos()) {
                groupIds.add(info.tableId());
              }
            }
          }
        }
      }
    }
    Map<Long, NodeTableStatistics> nodes = new TreeMap<>();
    for (long id : nodeIds) {
      NodeTableStatistics stats = nodeCache.get(id);
      if (stats == null && nodeTables.containsKey(id)) {
        stats = node(id);
        nodeCache.put(id, stats);
      }
      if (stats != null) {
        nodes.put(id, stats);
      }
    }
    Map<Long, RelGroupStatistics> groups = new TreeMap<>();
    for (long id : groupIds) {
      RelGroupStatistics stats = relCache.get(id);
      if (stats == null && relGroups.containsKey(id)) {
        stats = relGroup(id);
        relCache.put(id, stats);
      }
      if (stats != null) {
        groups.put(id, stats);
      }
    }
    return new PlannerStatistics(snapshotId, nodes, groups);
  }

  /** How many relationship directions were scanned for degrees; for collect-once checks. */
  synchronized int directionPasses() {
    return directionPasses;
  }

  private NodeTableStatistics node(long tableId) {
    NodeTable table = nodeTables.get(tableId);
    PlannerTableStatistics.NodeStatistics stats =
        PlannerTableStatistics.node(table, nodeStorage.get(tableId));
    CatalogEntry.NodeTablePayload payload =
        (CatalogEntry.NodeTablePayload) catalog.tableEntriesById().get(tableId).payload();
    Map<Integer, OptionalLong> distinct = new TreeMap<>();
    for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
      int column = payload.properties().columnIdOf(definition.propertyId());
      distinct.put(definition.propertyId(), stats.distinctValues().get(column));
    }
    PlannerTableStatistics.PrimaryKeyAvailability availability =
        PlannerTableStatistics.primaryKey(table);
    PrimaryKeyIndex primaryKey =
        switch (availability.mode()) {
          case NATIVE -> PrimaryKeyIndex.of(IndexAccessMode.NATIVE);
          case REBUILT -> PrimaryKeyIndex.of(IndexAccessMode.REBUILT);
          case SCAN -> PrimaryKeyIndex.scan(availability.reason());
        };
    return new NodeTableStatistics(
        tableId, stats.cardinality(), distinct, primaryKey, StatisticsSource.NATIVE);
  }

  private RelGroupStatistics relGroup(long groupId) {
    ReadSnapshot snapshot = file.acquireReadSnapshot();
    DirectionStatistics forward = null;
    DirectionStatistics backward = null;
    for (RelTable table : relGroups.get(groupId).tables()) {
      for (RelDirection direction : table.storedDirections()) {
        RelDirectionStatistics stats =
            RelDirectionStatistics.compute(table, direction, snapshot, governor, scope);
        directionPasses++;
        if (direction == RelDirection.FWD) {
          forward = sum(forward, stats);
        } else {
          backward = sum(backward, stats);
        }
      }
    }
    return new RelGroupStatistics(
        groupId,
        Optional.ofNullable(forward),
        Optional.ofNullable(backward),
        StatisticsSource.NATIVE);
  }

  /** Native estimates sum rows over inner tables and need every inner table's keys unique. */
  private static DirectionStatistics sum(DirectionStatistics total, RelDirectionStatistics next) {
    if (total == null) {
      return new DirectionStatistics(next.numRows(), next.numActiveBoundNodes(), next.maxDegree());
    }
    return new DirectionStatistics(
        Math.addExact(total.numRows(), next.numRows()),
        Math.addExact(total.numActiveBoundNodes(), next.numActiveBoundNodes()),
        Math.max(total.maxDegree(), next.maxDegree()));
  }
}
