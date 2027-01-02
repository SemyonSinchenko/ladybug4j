package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.optimizer.CycleShape;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeMoments;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeSlot;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DistinctValues;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.PrimaryKeyIndex;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.SecondaryIndex;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.SeedDegrees;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.ValueRange;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.StatisticsProvider;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.PredicateForms;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.DatabaseHeader;
import io.github.semyonsinchenko.ladybug4j.storage.NodeDegreeMoments;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.PlannerTableStatistics;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.RelTable;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Translates native storage statistics into the optimizer's {@link PlannerStatistics}, the one
 * place that sees both the storage and the optimizer module. Statistics of a table are computed on
 * its first request and cached for the life of the storage handles: the database is read-only, so
 * they never go stale within one open file. Index access modes are the exception: they are read
 * from the index descriptors on every collection, after the due denied rebuilds were retried,
 * because first use, eviction, a denied rebuild, and a retry change them. The snapshot tag is the
 * opened database's identity.
 *
 * <p>Node tables report their persisted cardinality, per-property HyperLogLog distinct-value
 * estimates, and primary-key index mode read from the index descriptors without loading or
 * rebuilding an index, except the retry of a denied rebuild whose back-off passed. Relationship
 * groups report per-direction row counts, active bound nodes, and maximum degrees from CSR headers,
 * summed over their inner tables. Every value is native except the distinct-value entry of a column
 * without HyperLogLog, which is reported as a heuristic.
 *
 * <p>Ownership: the collector borrows the open file, catalog, metadata, tables, governor, and scope
 * of its owner, which must outlive it. Collection holds no lease, pin, or buffer after it returns;
 * a failed or cancelled collection publishes nothing, because the statistics of one call reach the
 * cache only after every table of the call was collected and the checkpoint fingerprint of the file
 * was validated after the last read; a collection on a stale database fails before it reads.
 * Collection is serialized by a lock that a caller waits for at most {@link #DEFAULT_LOCK_WAIT};
 * the returned snapshots are immutable and shareable.
 */
public final class PlannerStatisticsCollector implements StatisticsProvider {

  /** How long {@link #collect} waits for a concurrent collection before failing. */
  public static final Duration DEFAULT_LOCK_WAIT =
      Duration.ofMillis(Limits.STATISTICS_LOCK_WAIT_MILLIS);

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
  private final Map<Long, Map<Integer, ValueRange>> relRangeCache = new HashMap<>();
  private final Map<Long, DegreeMoments> momentCache = new HashMap<>();
  private final boolean degreeMoments;
  private final Map<String, Double> cycleCache = new HashMap<>();
  // Keyed by table, columns and values; an absent sample is cached as an empty optional.
  private final Map<String, Optional<SeedDegrees>> seedCache = new HashMap<>();
  private final boolean cycleCounts;
  private final ReentrantLock lock = new ReentrantLock();
  private final Duration lockWait;
  // Written by close; read by collect under the lock.
  private volatile boolean closed;
  private final Runnable afterCollectionReads;
  private int nodePasses;
  private int directionPasses;
  private int momentPasses;
  private int cyclePasses;
  private int seedPasses;
  private int deniedPasses;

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
    this(
        file,
        catalog,
        metadata,
        nodeTables,
        relGroups,
        snapshotId,
        governor,
        scope,
        DEFAULT_LOCK_WAIT);
  }

  /**
   * A collector that, with {@code degreeMoments}, also computes per node table the degree moments
   * that {@code DegreeMomentEstimates} reads, and with {@code cycleCounts} samples the cycles of
   * query graphs that {@code ClosureSampleEstimates} reads.
   */
  public PlannerStatisticsCollector(
      PageFile file,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> nodeTables,
      Map<Long, RelGroup> relGroups,
      long snapshotId,
      MemoryGovernor governor,
      MemoryScope scope,
      boolean degreeMoments,
      boolean cycleCounts) {
    this(
        file,
        catalog,
        metadata,
        nodeTables,
        relGroups,
        snapshotId,
        governor,
        scope,
        DEFAULT_LOCK_WAIT,
        () -> {},
        degreeMoments,
        cycleCounts);
  }

  PlannerStatisticsCollector(
      PageFile file,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> nodeTables,
      Map<Long, RelGroup> relGroups,
      long snapshotId,
      MemoryGovernor governor,
      MemoryScope scope,
      Duration lockWait) {
    this(
        file,
        catalog,
        metadata,
        nodeTables,
        relGroups,
        snapshotId,
        governor,
        scope,
        lockWait,
        () -> {},
        false,
        false);
  }

  /**
   * A collector whose {@code afterCollectionReads} runs after the last table of a collecting call
   * and before its fingerprint validation, for tests that change the file at that point.
   */
  PlannerStatisticsCollector(
      PageFile file,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> nodeTables,
      Map<Long, RelGroup> relGroups,
      long snapshotId,
      MemoryGovernor governor,
      MemoryScope scope,
      Duration lockWait,
      Runnable afterCollectionReads) {
    this(
        file,
        catalog,
        metadata,
        nodeTables,
        relGroups,
        snapshotId,
        governor,
        scope,
        lockWait,
        afterCollectionReads,
        false,
        false);
  }

  private PlannerStatisticsCollector(
      PageFile file,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> nodeTables,
      Map<Long, RelGroup> relGroups,
      long snapshotId,
      MemoryGovernor governor,
      MemoryScope scope,
      Duration lockWait,
      Runnable afterCollectionReads,
      boolean degreeMoments,
      boolean cycleCounts) {
    this.degreeMoments = degreeMoments;
    this.cycleCounts = cycleCounts;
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
    this.lockWait = Objects.requireNonNull(lockWait, "lockWait");
    this.afterCollectionReads = Objects.requireNonNull(afterCollectionReads);
  }

  /**
   * The snapshot tag of a database: its native database ID and the header state a checkpoint
   * rewrites, folded into 64 bits. The ID alone survives a checkpoint; a {@code v0.22.1} checkpoint
   * that changes the catalog or storage writes them to newly allocated page ranges and records the
   * data file's page count ({@code Checkpointer::serializeCatalogAndMetadata}).
   */
  public static long snapshotIdOf(DatabaseHeader header) {
    UUID id = UUID.fromString(header.databaseIdString());
    long tag = mix(id.getMostSignificantBits());
    tag = mix(tag ^ id.getLeastSignificantBits());
    tag = mix(tag ^ pageRangeKey(header.catalogPageRange()));
    tag = mix(tag ^ pageRangeKey(header.metadataPageRange()));
    return mix(tag ^ Integer.toUnsignedLong(header.dataFileNumPages()));
  }

  /**
   * The SplitMix64 finalizer, a bijection that diffuses every input bit, so that changes to two
   * header fields cannot cancel out as they can under a linear fold.
   */
  private static long mix(long value) {
    long z = (value ^ (value >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }

  private static long pageRangeKey(PageRange range) {
    return (Integer.toUnsignedLong(range.startPageIdx()) << 32)
        | Integer.toUnsignedLong(range.numPages());
  }

  public long snapshotId() {
    return snapshotId;
  }

  /**
   * The statistics of every table {@code statement}'s query graphs bind, computing those not
   * collected yet. Waits at most the collector's lock wait for a concurrent collection.
   *
   * @throws CancellationException when the scope is closed before any table is read, or the thread
   *     is interrupted while waiting for the lock or reading degrees; nothing is published
   * @throws IllegalStateException when a concurrent collection holds the lock past the lock wait
   * @throws FormatException for malformed statistics or CSR headers, or a catalog property without
   *     a stored column; nothing is published
   * @throws
   *     io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException
   *     when a table not collected yet must be read from a stale database, or the file changed
   *     during the collection; nothing is published
   */
  @Override
  public PlannerStatistics collect(BoundStatement statement) {
    TreeSet<Long> nodeIds = new TreeSet<>();
    TreeSet<Long> groupIds = new TreeSet<>();
    Map<String, CycleShape> shapes = new TreeMap<>();
    List<SeedCandidate> seedCandidates = new ArrayList<>();
    BoundRegularQuery query =
        switch (statement) {
          case BoundRegularQuery regular -> regular;
        };
    for (NormalizedSingleQuery single : query.singleQueries()) {
      for (NormalizedQueryPart part : single.queryParts()) {
        for (BoundReadingClause reading : part.readingClauses()) {
          if (!(reading instanceof BoundMatchClause clause)) {
            continue;
          }
          for (QueryGraph graph : clause.collection().graphs()) {
            for (NodeExpression node : graph.nodes()) {
              for (PropertyInfo info : node.internalId().infos()) {
                nodeIds.add(info.tableId());
              }
              if (degreeMoments) {
                SeedCandidate candidate = seedCandidate(node, clause);
                if (candidate != null) {
                  seedCandidates.add(candidate);
                }
              }
            }
            for (RelExpression rel : graph.rels()) {
              for (PropertyInfo info : rel.internalId().infos()) {
                groupIds.add(info.tableId());
              }
              // A recursive relationship's outer internal ID carries no table infos; without its
              // inner tables the estimator reads a one-hop rate of 0 and sizes every expansion at
              // one row.
              if (rel.isRecursive()) {
                groupIds.addAll(rel.recursive().orElseThrow().relTableIds());
              }
            }
            if (cycleCounts) {
              for (CycleShape.Cycle cycle : CycleShape.cyclesOf(graph)) {
                CycleShape.of(cycle).ifPresent(shape -> shapes.putIfAbsent(shape.key(), shape));
              }
            }
          }
        }
      }
    }
    lock();
    try {
      if (closed || scope.isClosed()) {
        throw new CancellationException(
            "planner statistics scope " + scope.name() + " closed before collection");
      }
      Map<Long, NodeTableStatistics> nodes = new TreeMap<>();
      Map<Long, NodeTableStatistics> newNodes = new HashMap<>();
      for (long id : nodeIds) {
        NodeTableStatistics stats = nodeCache.get(id);
        if (stats == null && nodeTables.containsKey(id)) {
          // Only an uncached table reads the file; cached statistics were validated when collected.
          file.requireNotStale();
          stats = node(id);
          newNodes.put(id, stats);
        } else if (stats != null) {
          stats = withCurrentIndexes(id, stats);
        }
        if (stats != null) {
          nodes.put(id, stats);
        }
      }
      Map<Long, RelGroupStatistics> groups = new TreeMap<>();
      Map<Long, RelGroupStatistics> newGroups = new HashMap<>();
      for (long id : groupIds) {
        RelGroupStatistics stats = relCache.get(id);
        if (stats == null && relGroups.containsKey(id)) {
          file.requireNotStale();
          stats = relGroup(id);
          newGroups.put(id, stats);
        }
        if (stats != null) {
          groups.put(id, stats);
        }
      }
      Map<Long, DegreeMoments> moments = new TreeMap<>();
      Map<Long, DegreeMoments> newMoments = new HashMap<>();
      if (degreeMoments) {
        for (Map.Entry<Long, NodeTableStatistics> entry : nodes.entrySet()) {
          DegreeMoments stats = momentCache.get(entry.getKey());
          if (stats == null) {
            file.requireNotStale();
            stats = deniable(() -> moments(entry.getKey(), entry.getValue().cardinality()));
            if (stats == null) {
              continue;
            }
            newMoments.put(entry.getKey(), stats);
          }
          moments.put(entry.getKey(), stats);
        }
      }
      Map<String, Double> cycles = new TreeMap<>();
      Map<String, Double> newCycles = new HashMap<>();
      for (CycleShape shape : shapes.values()) {
        Double count = cycleCache.get(shape.key());
        if (count == null && !cycleCache.containsKey(shape.key())) {
          file.requireNotStale();
          cyclePasses++;
          OptionalDouble sampled =
              deniable(
                  () ->
                      CycleSampler.count(
                          shape,
                          relGroups,
                          nodes,
                          groups,
                          mix(snapshotId ^ shape.key().hashCode()),
                          file.acquireReadSnapshot(),
                          governor,
                          scope));
          if (sampled == null) {
            continue;
          }
          // An unsampled shape is cached as absent, so it is not tried again.
          count = sampled.isPresent() ? sampled.getAsDouble() : null;
          newCycles.put(shape.key(), count);
        }
        if (count != null) {
          cycles.put(shape.key(), count);
        }
      }
      if (!newNodes.isEmpty()
          || !newGroups.isEmpty()
          || !newMoments.isEmpty()
          || !newCycles.isEmpty()) {
        afterCollectionReads.run();
        file.requireUnchanged();
      }
      Map<String, SeedDegrees> seeds = new TreeMap<>();
      Map<String, Optional<SeedDegrees>> newSeeds = new HashMap<>();
      for (SeedCandidate candidate : seedCandidates) {
        Optional<SeedDegrees> sampled = seedCache.get(candidate.key());
        if (sampled == null) {
          sampled = newSeeds.get(candidate.key());
        }
        if (sampled == null) {
          file.requireNotStale();
          seedPasses++;
          sampled =
              deniable(
                  () ->
                      SeedDegreeSampler.sample(
                          candidate.key(),
                          nodeTables.get(candidate.tableId()),
                          candidate.equalities(),
                          seedSources(candidate.tableId()),
                          file.acquireReadSnapshot(),
                          governor,
                          scope));
          if (sampled == null) {
            continue;
          }
          newSeeds.put(candidate.key(), sampled);
        }
        // The cache is keyed by values, the statistics by the pattern node reading them.
        sampled.ifPresent(
            found ->
                seeds.put(
                    candidate.nodeId(),
                    new SeedDegrees(
                        candidate.nodeId(),
                        candidate.predicates(),
                        found.nodes(),
                        found.degreeSums())));
      }
      if (!newSeeds.isEmpty()) {
        afterCollectionReads.run();
        file.requireUnchanged();
      }
      Map<Long, Map<Integer, ValueRange>> relationshipRanges = new TreeMap<>();
      for (long id : groups.keySet()) {
        relationshipRanges.put(id, relRangeCache.computeIfAbsent(id, this::relationshipRanges));
      }
      PlannerStatistics statistics =
          new PlannerStatistics(
              snapshotId, nodes, groups, relationshipRanges, moments, cycles, seeds);
      nodeCache.putAll(newNodes);
      relCache.putAll(newGroups);
      momentCache.putAll(newMoments);
      cycleCache.putAll(newCycles);
      seedCache.putAll(newSeeds);
      return statistics;
    } finally {
      lock.unlock();
    }
  }

  /** How many node-table statistics were computed, published or not; for collect-once checks. */
  int nodePasses() {
    lock();
    try {
      return nodePasses;
    } finally {
      lock.unlock();
    }
  }

  /** How many relationship directions were scanned for degrees; for collect-once checks. */
  int directionPasses() {
    lock();
    try {
      return directionPasses;
    } finally {
      lock.unlock();
    }
  }

  /** How many node tables' degree moments were computed, published or not. */
  int momentPasses() {
    lock();
    try {
      return momentPasses;
    } finally {
      lock.unlock();
    }
  }

  /** How many cycle shapes were sampled, published or not. */
  int cyclePasses() {
    lock();
    try {
      return cyclePasses;
    } finally {
      lock.unlock();
    }
  }

  /** How many seed-degree samples were taken, published or not. */
  int seedPasses() {
    lock();
    try {
      return seedPasses;
    } finally {
      lock.unlock();
    }
  }

  /** Degree-moment, cycle and seed passes denied by memory, for tests. */
  int deniedPasses() {
    lock();
    try {
      return deniedPasses;
    } finally {
      lock.unlock();
    }
  }

  /**
   * A pattern node whose conjuncts in {@code clause} equate properties of its single table with
   * string or integer literals: the columns and values a seed-degree sample matches. Null for a
   * node over several tables or without such conjuncts.
   */
  private record SeedCandidate(
      String nodeId, long tableId, List<SeedDegreeSampler.Equality> equalities, String key) {
    List<String> predicates() {
      List<String> names = new ArrayList<>();
      for (SeedDegreeSampler.Equality equality : equalities) {
        names.add(equality.predicate());
      }
      return names;
    }
  }

  private SeedCandidate seedCandidate(NodeExpression node, BoundMatchClause clause) {
    if (clause.predicate().isEmpty() || node.internalId().infos().size() != 1) {
      return null;
    }
    long tableId = node.internalId().infos().getFirst().tableId();
    NodeTable table = nodeTables.get(tableId);
    CatalogEntry entry = catalog.tableEntriesById().get(tableId);
    if (table == null || entry == null) {
      return null;
    }
    CatalogEntry.NodeTablePayload payload = (CatalogEntry.NodeTablePayload) entry.payload();
    List<SeedDegreeSampler.Equality> equalities = new ArrayList<>();
    StringBuilder key = new StringBuilder().append(tableId);
    for (BoundExpression conjunct : PredicateForms.conjuncts(clause.predicate().get())) {
      if (conjunct.expressionType() != ExpressionType.EQUALS || conjunct.children().size() != 2) {
        continue;
      }
      BoundExpression left = conjunct.children().get(0);
      BoundExpression right = conjunct.children().get(1);
      PropertyExpression property =
          left instanceof PropertyExpression p
              ? p
              : right instanceof PropertyExpression p ? p : null;
      BoundExpression other = property == left ? right : left;
      if (property == null
          || !(other instanceof LiteralExpression literal)
          || !property.variableUniqueName().equals(node.uniqueName())
          || property.infos().size() != 1
          || !property.infos().getFirst().exists()) {
        continue;
      }
      int column = payload.properties().columnIdOf(property.infos().getFirst().propertyId());
      if (column < 0 || column >= table.columnCount()) {
        continue;
      }
      LogicalTypeId stored = table.columnType(column).type().id();
      SeedDegreeSampler.Equality equality;
      if (literal.value() instanceof BoundValue.StringValue string
          && stored == LogicalTypeId.STRING) {
        equality =
            SeedDegreeSampler.Equality.string(
                conjunct.uniqueName(), column, string.value().copyBytes());
      } else if (literal.value() instanceof BoundValue.IntegerValue integer
          && (stored == LogicalTypeId.INT64 || stored == LogicalTypeId.SERIAL)) {
        equality =
            SeedDegreeSampler.Equality.integer(conjunct.uniqueName(), column, integer.value());
      } else {
        continue;
      }
      equalities.add(equality);
      key.append('|').append(column).append('=');
      if (equality.isString()) {
        key.append('s').append(HexFormat.of().formatHex(equality.utf8()));
      } else {
        key.append('i').append(equality.integer());
      }
    }
    return equalities.isEmpty()
        ? null
        : new SeedCandidate(node.internalId().uniqueName(), tableId, equalities, key.toString());
  }

  /** Every stored direction of every relationship table bound to node table {@code tableId}. */
  private List<SeedDegreeSampler.Source> seedSources(long tableId) {
    List<SeedDegreeSampler.Source> sources = new ArrayList<>();
    for (RelGroup group : new TreeMap<>(relGroups).values()) {
      for (RelTable table : group.tables()) {
        for (RelDirection direction : table.storedDirections()) {
          long bound = direction == RelDirection.FWD ? table.srcTableId() : table.dstTableId();
          if (bound == tableId) {
            sources.add(
                new SeedDegreeSampler.Source(
                    table,
                    direction,
                    new DegreeSlot(
                        group.groupId(),
                        direction == RelDirection.FWD
                            ? ExtendDirection.FWD
                            : ExtendDirection.BWD)));
          }
        }
      }
    }
    return sources;
  }

  /** How many node tables and relationship groups have published statistics. */
  int cachedTables() {
    lock();
    try {
      return nodeCache.size() + relCache.size();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Makes every later collection fail as cancelled and waits, at most the lock wait, for a running
   * one to end, so it releases the buffers it leased from the owner's scope before the owner closes
   * that scope and the file. A collection still running after the wait is left to fail on the
   * closed file; its leases are then reported by the scope's close.
   */
  void close() {
    closed = true;
    boolean acquired = false;
    try {
      acquired = lock.tryLock(lockWait.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      if (acquired) {
        lock.unlock();
      }
    }
  }

  /**
   * The statistic {@code pass} computes, or {@code null} when the memory budget or a governor limit
   * denies the pass: degree moments, cycle samples and seed samples only refine estimates, so a
   * statement is planned without the denied one, as if it were missing, and the next collection
   * computes it again.
   */
  private <T> T deniable(Supplier<T> pass) {
    try {
      return pass.get();
    } catch (MemoryLimitExceededException denied) {
      deniedPasses++;
      return null;
    }
  }

  /** The collection lock, for tests that hold it from another thread. */
  ReentrantLock collectionLock() {
    return lock;
  }

  private void lock() {
    boolean acquired;
    try {
      acquired = lock.tryLock(lockWait.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new CancellationException("interrupted while waiting to collect planner statistics");
    }
    if (!acquired) {
      throw new IllegalStateException(
          "timed out after "
              + lockWait
              + " waiting for a concurrent planner statistics collection");
    }
  }

  private NodeTableStatistics node(long tableId) {
    NodeTable table = nodeTables.get(tableId);
    PlannerTableStatistics.NodeStatistics stats =
        PlannerTableStatistics.node(table, nodeStorage.get(tableId));
    CatalogEntry.NodeTablePayload payload =
        (CatalogEntry.NodeTablePayload) catalog.tableEntriesById().get(tableId).payload();
    Map<Integer, DistinctValues> distinct = new TreeMap<>();
    Map<Integer, ValueRange> ranges = new TreeMap<>();
    for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
      int column = payload.properties().columnIdOf(definition.propertyId());
      if (column < 0 || column >= stats.distinctValues().size()) {
        throw new FormatException(
            table.tableName()
                + "."
                + definition.name()
                + ": catalog column "
                + column
                + " is not one of the "
                + stats.distinctValues().size()
                + " stored columns");
      }
      OptionalLong estimate = stats.distinctValues().get(column);
      distinct.put(
          definition.propertyId(),
          estimate.isPresent()
              ? DistinctValues.estimated(estimate.getAsLong())
              : DistinctValues.withoutHyperLogLog());
      stats
          .ranges()
          .get(column)
          .ifPresent(
              range ->
                  ranges.put(definition.propertyId(), new ValueRange(range.min(), range.max())));
    }
    IndexStatistics indexes = indexes(table, payload);
    nodePasses++;
    return new NodeTableStatistics(
        tableId,
        stats.cardinality(),
        distinct,
        ranges,
        indexes.primaryKey(),
        indexes.secondary(),
        StatisticsSource.NATIVE);
  }

  /** The index access modes of one node table at collection time. */
  private record IndexStatistics(PrimaryKeyIndex primaryKey, List<SecondaryIndex> secondary) {}

  /**
   * Cached statistics with the table's current index access modes: an index's mode changes after
   * its first use, an eviction, a denied rebuild, and a retry, so modes are never served from the
   * cache. Reads descriptors only, after retrying the due denied rebuilds.
   */
  private NodeTableStatistics withCurrentIndexes(long tableId, NodeTableStatistics cached) {
    CatalogEntry.NodeTablePayload payload =
        (CatalogEntry.NodeTablePayload) catalog.tableEntriesById().get(tableId).payload();
    IndexStatistics indexes = indexes(nodeTables.get(tableId), payload);
    if (indexes.primaryKey().equals(cached.primaryKey())
        && indexes.secondary().equals(cached.secondaryIndexes())) {
      return cached;
    }
    return new NodeTableStatistics(
        cached.tableId(),
        cached.cardinality(),
        cached.distinctValues(),
        cached.ranges(),
        indexes.primaryKey(),
        indexes.secondary(),
        cached.source());
  }

  /**
   * The planner's access-path read of one node table: retries its denied index rebuilds whose
   * back-off passed and whose bytes are free, then reads the primary-key and secondary index modes
   * from the descriptors.
   */
  private IndexStatistics indexes(NodeTable table, CatalogEntry.NodeTablePayload payload) {
    table.retryDeniedIndexRebuilds();
    PlannerTableStatistics.PrimaryKeyAvailability availability =
        PlannerTableStatistics.primaryKey(table);
    PrimaryKeyIndex primaryKey =
        switch (availability.mode()) {
          case NATIVE -> PrimaryKeyIndex.of(IndexAccessMode.NATIVE);
          case REBUILT -> PrimaryKeyIndex.of(IndexAccessMode.REBUILT);
          case SCAN -> PrimaryKeyIndex.scan(availability.reason());
        };
    List<SecondaryIndex> secondary = new ArrayList<>();
    for (PlannerTableStatistics.SecondaryIndexAvailability index :
        PlannerTableStatistics.secondaryIndexes(table)) {
      int propertyId = -1;
      for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
        if (payload.properties().columnIdOf(definition.propertyId()) == index.columnId()) {
          propertyId = definition.propertyId();
        }
      }
      if (propertyId < 0) {
        continue;
      }
      secondary.add(
          switch (index.mode()) {
            case NATIVE ->
                new SecondaryIndex(
                    propertyId, index.name(), Optional.of(IndexAccessMode.NATIVE), "");
            case REBUILT ->
                new SecondaryIndex(
                    propertyId, index.name(), Optional.of(IndexAccessMode.REBUILT), "");
            case SCAN ->
                new SecondaryIndex(propertyId, index.name(), Optional.empty(), index.reason());
          });
    }
    return new IndexStatistics(primaryKey, List.copyOf(secondary));
  }

  /**
   * Per catalog property ID, the value range of a relationship group's property over its inner
   * tables: the union of {@link RelTable#valueRange}; a property without a range in some inner
   * table that stores it has none. Reads metadata only.
   */
  private Map<Integer, ValueRange> relationshipRanges(long groupId) {
    Map<Integer, ValueRange> ranges = new TreeMap<>();
    CatalogEntry entry = catalog.tableEntriesById().get(groupId);
    if (entry == null) {
      return ranges;
    }
    for (CatalogEntry.PropertyDefinition definition : entry.payload().properties().definitions()) {
      double min = Double.POSITIVE_INFINITY;
      double max = Double.NEGATIVE_INFINITY;
      boolean complete = true;
      for (RelTable table : relGroups.get(groupId).tables()) {
        for (int column = 1; column < table.columnCount(); column++) {
          if (table.columnName(column).equalsIgnoreCase(definition.name())) {
            double[] range = table.valueRange(column);
            if (range == null) {
              complete = false;
            } else {
              min = Math.min(min, range[0]);
              max = Math.max(max, range[1]);
            }
          }
        }
      }
      if (complete && min <= max) {
        ranges.put(definition.propertyId(), new ValueRange(min, max));
      }
    }
    return ranges;
  }

  /**
   * The degree moments of node table {@code tableId} over every stored direction of every
   * relationship group bound to it, read from CSR headers in one aligned pass.
   */
  private DegreeMoments moments(long tableId, long nodes) {
    List<DegreeSlot> slots = new ArrayList<>();
    List<NodeDegreeMoments.Source> sources = new ArrayList<>();
    for (RelGroup group : new TreeMap<>(relGroups).values()) {
      for (RelTable table : group.tables()) {
        for (RelDirection direction : table.storedDirections()) {
          long bound = direction == RelDirection.FWD ? table.srcTableId() : table.dstTableId();
          if (bound != tableId) {
            continue;
          }
          DegreeSlot slot =
              new DegreeSlot(
                  group.groupId(),
                  direction == RelDirection.FWD ? ExtendDirection.FWD : ExtendDirection.BWD);
          int index = slots.indexOf(slot);
          if (index < 0) {
            index = slots.size();
            slots.add(slot);
          }
          sources.add(new NodeDegreeMoments.Source(table, direction, index));
        }
      }
    }
    momentPasses++;
    NodeDegreeMoments computed =
        NodeDegreeMoments.compute(
            sources, slots.size(), file.acquireReadSnapshot(), governor, scope);
    double[] sums = new double[slots.size()];
    double[] products = new double[slots.size() * (slots.size() + 1) / 2];
    int pair = 0;
    for (int a = 0; a < slots.size(); a++) {
      sums[a] = computed.sum(a);
      for (int b = a; b < slots.size(); b++) {
        products[pair++] = computed.product(a, b);
      }
    }
    return new DegreeMoments(tableId, nodes, slots, sums, products);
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

  /**
   * Native estimates sum rows over inner tables and need every inner table's keys unique; the
   * lookup-join fan-out reads the worst inner table's degree ratio, and fails closed when any inner
   * table has no relationship in the direction.
   */
  private static DirectionStatistics sum(DirectionStatistics total, RelDirectionStatistics next) {
    DirectionStatistics table =
        new DirectionStatistics(next.numRows(), next.numActiveBoundNodes(), next.maxDegree());
    if (total == null) {
      return table;
    }
    return new DirectionStatistics(
        Math.addExact(total.numRows(), next.numRows()),
        Math.addExact(total.numActiveBoundNodes(), next.numActiveBoundNodes()),
        Math.max(total.maxDegree(), next.maxDegree()),
        total.maxDegreeRatio() == 0 || table.maxDegreeRatio() == 0
            ? 0
            : Math.max(total.maxDegreeRatio(), table.maxDegreeRatio()));
  }
}
