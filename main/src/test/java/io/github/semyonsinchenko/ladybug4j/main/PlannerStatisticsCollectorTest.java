package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSet;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.planner.OptimizerFixtureDatabase;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DistinctValues;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.DatabaseHeader;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Statistics of the optimizer fixture database through {@link PlannerStatisticsCollector}: each
 * table is collected once per open database, a failed or cancelled collection publishes nothing,
 * the collection lock wait is bounded, and leases, pins, and governor reservations return to their
 * baseline on success, failure, and cancellation. The counts against the native oracle are in
 * {@link PlannerStatisticsNativeOracleTest}.
 */
class PlannerStatisticsCollectorTest {

  private MemoryScope scope;
  private MemoryGovernor governor;
  private OptimizerFixtureDatabase database;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("statistics-collector", ScopeRole.QUERY);
    governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    database = NativeFixtures.optimizerDatabase(governor, scope);
  }

  @AfterEach
  void close() {
    database.close();
    scope.close();
  }

  private CatalogEntry table(String name) {
    return database.snapshot.catalog().tableByName(name);
  }

  @Test
  void aColumnWithoutHyperLogLogIsReportedAsAHeuristic() {
    long tag = table("Tag").oid().value();
    PlannerStatisticsCollector collector =
        collector(withRegisters(tag, 1, null), database.snapshot.catalog(), scope);
    NodeTableStatistics stats =
        collector.collect(database.bind("MATCH (t:Tag) RETURN t.ID")).nodeTables().get(tag);
    CatalogEntry.NodeTablePayload payload = (CatalogEntry.NodeTablePayload) table("Tag").payload();
    int heuristics = 0;
    for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
      DistinctValues distinct = stats.distinctValues().get(definition.propertyId());
      if (payload.properties().columnIdOf(definition.propertyId()) == 1) {
        assertEquals(DistinctValues.withoutHyperLogLog(), distinct, definition.name());
        heuristics++;
      } else {
        assertEquals(StatisticsSource.NATIVE, distinct.source(), definition.name());
        assertTrue(distinct.estimate().isPresent(), definition.name());
      }
    }
    assertEquals(1, heuristics);
    assertEquals(StatisticsSource.NATIVE, stats.source(), "the cardinality stays native");
  }

  @Test
  void eachTableIsCollectedOncePerOptimizedStatement() {
    BoundStatement first =
        database.bind("MATCH (a:Person)-[:knows]->(b:Person) RETURN a.firstName");
    BoundStatement second =
        database.bind("MATCH (a:Person)-[:knows]->(b:Person) WHERE b.ID = 3 RETURN COUNT(*)");
    PlannerStatistics one = database.collector.collect(first);
    OptimizedPlan firstPlan =
        Optimizer.optimize(first, Optional.of(one), database.collector.snapshotId());
    assertEquals(1, database.collector.nodePasses(), "Person");
    assertEquals(2, database.collector.directionPasses(), "knows stores both directions");
    PlannerStatistics two = database.collector.collect(second);
    OptimizedPlan secondPlan =
        Optimizer.optimize(second, Optional.of(two), database.collector.snapshotId());
    assertEquals(1, database.collector.nodePasses(), "the second statement reuses Person");
    assertEquals(2, database.collector.directionPasses(), "the second statement reuses knows");
    assertEquals(one, two);
    assertEquals(database.collector.snapshotId(), one.snapshotId());
    assertTrue(firstPlan.plan().estimates().isPresent(), firstPlan.trace().render());
    assertTrue(secondPlan.plan().estimates().isPresent(), secondPlan.trace().render());
  }

  @Test
  void degreeMomentsAreCollectedOnlyWhenAskedAndOncePerNodeTable() {
    BoundStatement first =
        database.bind("MATCH (a:Person)-[:knows]->(b:Person) RETURN a.firstName");
    BoundStatement second =
        database.bind("MATCH (a:Person)-[:knows]->(b:Person) WHERE b.ID = 3 RETURN COUNT(*)");
    assertEquals(Map.of(), database.collector.collect(first).degreeMoments());
    assertEquals(0, database.collector.momentPasses(), "off by default");

    PlannerStatisticsCollector collector =
        new PlannerStatisticsCollector(
            database.file,
            database.snapshot.catalog(),
            database.metadata,
            database.nodeTables,
            database.relGroups,
            database.collector.snapshotId(),
            governor,
            scope,
            true,
            false);
    long baselineBytes = governor.outstandingBytes();
    PlannerStatistics one = collector.collect(first);
    long person = table("Person").oid().value();
    long knows = table("knows").oid().value();
    assertEquals(List.of(person), List.copyOf(one.degreeMoments().keySet()));
    assertEquals(1, collector.momentPasses());
    PlannerStatistics.DegreeMoments moments = one.degreeMoments().get(person);
    assertEquals(one.nodeTables().get(person).cardinality(), moments.nodes());
    for (ExtendDirection direction : List.of(ExtendDirection.FWD, ExtendDirection.BWD)) {
      int slot = moments.indexOf(new PlannerStatistics.DegreeSlot(knows, direction));
      assertTrue(slot >= 0, direction.toString());
      PlannerStatistics.DirectionStatistics stats =
          (direction == ExtendDirection.FWD
                  ? one.relGroups().get(knows).forward()
                  : one.relGroups().get(knows).backward())
              .orElseThrow();
      // Every knows row has a Person at both ends, so a slot's degrees sum to the row count, and
      // the squared degrees are at least the degrees and at most the maximum degree times them.
      assertEquals((double) stats.numRows(), moments.sum(slot), direction.toString());
      assertTrue(moments.product(slot, slot) >= moments.sum(slot), direction.toString());
      assertTrue(
          moments.product(slot, slot) <= (double) stats.maxDegree() * stats.numRows(),
          direction.toString());
    }
    assertEquals(one, collector.collect(second));
    assertEquals(1, collector.momentPasses(), "the second statement reuses Person's moments");
    assertEquals(baselineBytes, governor.outstandingBytes(), "nothing stays reserved");
  }

  /**
   * A degree-moment pass the governor denies leaves the table without moments for that statement,
   * as if they were missing, instead of failing it; nothing of it is cached, so the next collection
   * with memory free computes them.
   */
  @Test
  void aDeniedMomentPassPlansWithoutMomentsAndIsRetried() {
    // No relationship is bound, so the moment pass over Person's knows headers is the only reader
    // that allocates.
    BoundStatement statement = database.bind("MATCH (a:Person) RETURN a.firstName");
    PlannerStatisticsCollector collector =
        new PlannerStatisticsCollector(
            database.file,
            database.snapshot.catalog(),
            database.metadata,
            database.nodeTables,
            database.relGroups,
            database.collector.snapshotId(),
            governor,
            scope,
            true,
            false);
    long baselineBytes = governor.outstandingBytes();
    long hog = governor.limitBytes() - governor.outstandingBytes() - 1;
    governor.reserve(hog);
    PlannerStatistics denied;
    try {
      denied = collector.collect(statement);
    } finally {
      governor.abandonReservation(hog);
    }
    long person = table("Person").oid().value();
    assertEquals(Map.of(), denied.degreeMoments());
    assertTrue(denied.nodeTables().containsKey(person), "the other statistics are collected");
    assertEquals(1, collector.deniedPasses());
    assertEquals(baselineBytes, governor.outstandingBytes(), "the denied pass released its bytes");
    PlannerStatistics retried = collector.collect(statement);
    assertEquals(List.of(person), List.copyOf(retried.degreeMoments().keySet()));
    assertEquals(1, collector.deniedPasses());
  }

  @Test
  void aRecursiveRelationshipCollectsItsInnerTables() {
    long knows = table("knows").oid().value();
    PlannerStatistics stats =
        database.collector.collect(
            database.bind("MATCH (a:Person)-[:knows*1..2]->(b:Person) RETURN COUNT(*)"));
    assertTrue(stats.relGroups().containsKey(knows), stats.relGroups().keySet().toString());
    assertEquals(2, database.collector.directionPasses(), "knows stores both directions");
  }

  @Test
  void aPrimaryKeySourceStartsTheRecursiveExtend() {
    BoundStatement statement =
        database.bind(
            "MATCH (p:Person)-[:knows*1..2]->(f:Person)<-[:commentHasCreator]-(m:Comment) "
                + "WHERE p.ID = 1000001 RETURN COUNT(*)");
    OptimizedPlan optimized =
        Optimizer.optimize(
            statement,
            Optional.of(database.collector.collect(statement)),
            database.collector.snapshotId());
    List<RecursiveExtend> recursiveExtends = new ArrayList<>();
    collectRecursive(optimized.plan().root(), recursiveExtends);
    assertEquals(1, recursiveExtends.size(), optimized.plan().explain());
    assertEquals(
        "p", recursiveExtends.getFirst().boundNode().variableName(), optimized.trace().render());
  }

  private static void collectRecursive(LogicalOperator operator, List<RecursiveExtend> out) {
    if (operator instanceof RecursiveExtend extend) {
      out.add(extend);
    }
    for (LogicalOperator child : operator.children()) {
      collectRecursive(child, out);
    }
  }

  @Test
  void resourcesReturnToTheirBaselineAndNothingIsPublishedOnFailureOrCancellation() {
    long baseline = governor.outstandingBytes();
    long person = table("Person").oid().value();
    long tag = table("Tag").oid().value();
    assertTrue(person < tag, "Person is collected before the corrupted Tag");
    BoundStatement personOnly = database.bind("MATCH (a:Person) RETURN a.ID");
    BoundStatement knows =
        database.bind("MATCH (a:Person)-[:knows]->(b:Person) RETURN a.firstName");
    database.collector.collect(knows);
    assertBalanced(baseline, "success");

    PlannerStatisticsCollector broken =
        collector(withRegisters(tag, 1, new byte[3]), database.snapshot.catalog(), scope);
    BoundStatement interest =
        database.bind("MATCH (a:Person)-[:hasInterest]->(t:Tag) RETURN COUNT(*)");
    FormatException failure = assertThrows(FormatException.class, () -> broken.collect(interest));
    assertTrue(failure.getMessage().contains("Tag."), failure.getMessage());
    assertEquals(1, broken.nodePasses(), "Person was computed before Tag failed");
    assertEquals(0, broken.directionPasses());
    assertEquals(0, broken.cachedTables(), "the failed call published nothing");
    broken.collect(personOnly);
    assertEquals(2, broken.nodePasses(), "Person is recomputed, so it was not published");
    assertEquals(1, broken.cachedTables());
    assertBalanced(baseline, "failure");

    MemoryScope closed = scope.createChild("cancelled", ScopeRole.WORKER);
    closed.close();
    PlannerStatisticsCollector cancelled =
        collector(database.metadata, database.snapshot.catalog(), closed);
    CancellationException scopeClosed =
        assertThrows(CancellationException.class, () -> cancelled.collect(knows));
    assertTrue(scopeClosed.getMessage().contains("cancelled"), scopeClosed.getMessage());
    CancellationException nodeOnlyClosed =
        assertThrows(CancellationException.class, () -> cancelled.collect(personOnly));
    assertTrue(nodeOnlyClosed.getMessage().contains("closed"), nodeOnlyClosed.getMessage());
    assertEquals(0, cancelled.nodePasses(), "a closed scope is reported before any read");
    assertEquals(0, cancelled.directionPasses());
    assertEquals(0, cancelled.cachedTables(), "the cancelled calls published nothing");
    assertBalanced(baseline, "scope cancellation");

    PlannerStatisticsCollector fresh =
        collector(database.metadata, database.snapshot.catalog(), scope);
    Thread.currentThread().interrupt();
    try {
      assertThrows(CancellationException.class, () -> fresh.collect(knows));
      assertTrue(Thread.currentThread().isInterrupted(), "the interrupt status is kept");
    } finally {
      Thread.interrupted();
    }
    assertEquals(0, fresh.nodePasses());
    assertEquals(0, fresh.cachedTables());
    assertBalanced(baseline, "interrupt");
    assertEquals(database.collector.collect(knows), fresh.collect(knows));
  }

  @Test
  @Timeout(60)
  void aCollectionWaitsForTheLockOnlyUntilItsTimeout() throws InterruptedException {
    PlannerStatisticsCollector collector =
        new PlannerStatisticsCollector(
            database.file,
            database.snapshot.catalog(),
            database.metadata,
            database.nodeTables,
            database.relGroups,
            database.collector.snapshotId(),
            governor,
            scope,
            Duration.ofMillis(50));
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<Throwable> holderFailure = new AtomicReference<>();
    Thread holder =
        new Thread(
            () -> {
              try {
                if (!collector.collectionLock().tryLock(10, TimeUnit.SECONDS)) {
                  throw new AssertionError("holder did not get the lock");
                }
                try {
                  held.countDown();
                  if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new AssertionError("holder was not released");
                  }
                } finally {
                  collector.collectionLock().unlock();
                }
              } catch (Throwable thrown) {
                holderFailure.set(thrown);
              }
            },
            "statistics-lock-holder");
    holder.start();
    try {
      assertTrue(held.await(10, TimeUnit.SECONDS), "holder took the lock");
      BoundStatement statement = database.bind("MATCH (a:Person) RETURN a.ID");
      IllegalStateException timeout =
          assertThrows(IllegalStateException.class, () -> collector.collect(statement));
      assertEquals(
          "timed out after PT0.05S waiting for a concurrent planner statistics collection",
          timeout.getMessage());
    } finally {
      release.countDown();
      holder.join(10_000);
    }
    assertFalse(holder.isAlive());
    assertNull(holderFailure.get());
    assertEquals(0, collector.cachedTables());
    collector.collect(database.bind("MATCH (a:Person) RETURN a.ID"));
    assertEquals(1, collector.cachedTables());
  }

  /**
   * Closing the collector waits for a running collection, so its leases end before the owner closes
   * the scope they come from, and every later collection fails as cancelled.
   */
  @Test
  @Timeout(60)
  void closeWaitsForARunningCollectionAndCancelsLaterOnes() throws InterruptedException {
    PlannerStatisticsCollector collector =
        new PlannerStatisticsCollector(
            database.file,
            database.snapshot.catalog(),
            database.metadata,
            database.nodeTables,
            database.relGroups,
            database.collector.snapshotId(),
            governor,
            scope,
            Duration.ofSeconds(30));
    CountDownLatch held = new CountDownLatch(1);
    AtomicBoolean released = new AtomicBoolean();
    Thread holder =
        new Thread(
            () -> {
              collector.collectionLock().lock();
              try {
                held.countDown();
                Thread.sleep(200);
                released.set(true);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              } finally {
                collector.collectionLock().unlock();
              }
            },
            "statistics-collection");
    holder.start();
    assertTrue(held.await(10, TimeUnit.SECONDS), "the collection took the lock");
    collector.close();
    assertTrue(released.get(), "close returned only after the running collection ended");
    holder.join(10_000);
    assertFalse(holder.isAlive());
    BoundStatement statement = database.bind("MATCH (a:Person) RETURN a.ID");
    assertThrows(CancellationException.class, () -> collector.collect(statement));
    assertEquals(0, collector.cachedTables());
  }

  @Test
  void aCatalogPropertyWithoutAStoredColumnIsAFormatError() {
    CatalogEntry person = table("Person");
    CatalogEntry.NodeTablePayload payload = (CatalogEntry.NodeTablePayload) person.payload();
    CatalogEntry.PropertyCollection properties = payload.properties();
    int columns = properties.definitions().size();
    CatalogEntry.PropertyDefinition template = properties.definitions().getLast();
    List<CatalogEntry.PropertyDefinition> definitions = new ArrayList<>(properties.definitions());
    definitions.add(
        new CatalogEntry.PropertyDefinition(
            properties.nextPropertyId(), "extra", template.type(), template.defaultExpression()));
    Map<Integer, Integer> columnIds = new HashMap<>(properties.propertyIdToColumnId());
    columnIds.put(properties.nextPropertyId(), columns);
    CatalogEntry.NodeTablePayload widened =
        new CatalogEntry.NodeTablePayload(
            "",
            new CatalogEntry.PropertyCollection(
                properties.nextColumnId() + 1,
                properties.nextPropertyId() + 1,
                definitions,
                columnIds),
            payload.primaryKeyName(),
            payload.sortedByProperties(),
            payload.csr(),
            payload.csrChangeEpoch(),
            payload.storage(),
            payload.storageFormatCode(),
            payload.partitioning(),
            payload.partitionChild());
    Catalog catalog = database.snapshot.catalog();
    List<CatalogEntry> entries = new ArrayList<>();
    for (CatalogEntry entry : catalog.tables().entries()) {
      entries.add(
          entry == person
              ? new CatalogEntry(
                  entry.nativeTag(),
                  entry.kind(),
                  entry.name(),
                  entry.oid(),
                  entry.hasParent(),
                  entry.sourceOffset(),
                  widened)
              : entry);
    }
    Catalog mismatched =
        new Catalog(
            new CatalogSet(catalog.tables().name(), catalog.tables().nextOid(), entries),
            catalog.sequences(),
            catalog.functions(),
            catalog.types(),
            catalog.indexes(),
            catalog.macros(),
            catalog.internalTables(),
            catalog.internalSequences(),
            catalog.internalFunctions(),
            catalog.graphs(),
            catalog.consumedBytes());
    PlannerStatisticsCollector collector = collector(database.metadata, mismatched, scope);
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> collector.collect(database.bind("MATCH (a:Person) RETURN a.ID")));
    assertEquals(
        "Person.extra: catalog column "
            + columns
            + " is not one of the "
            + columns
            + " stored columns",
        failure.getMessage());
    assertEquals(0, collector.cachedTables());
  }

  @Test
  void theSnapshotTagChangesWithTheCheckpointedHeaderState() {
    DatabaseHeader header;
    try (PageFile.Lease lease = database.file.leaseHeaderPage()) {
      header =
          DatabaseHeader.decode(
              FormatReader.over(lease.readPage(0), 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
    }
    long tag = PlannerStatisticsCollector.snapshotIdOf(header);
    assertEquals(database.collector.snapshotId(), tag);
    PageRange catalog = header.catalogPageRange();
    PageRange metadata = header.metadataPageRange();
    List<DatabaseHeader> checkpointed =
        List.of(
            new DatabaseHeader(
                new PageRange(catalog.startPageIdx() + 1, catalog.numPages()),
                metadata,
                header.dataFileNumPages(),
                header.databaseId(),
                header.storageVersion(),
                header.headerFormatVersion()),
            new DatabaseHeader(
                catalog,
                new PageRange(metadata.startPageIdx() + 2, metadata.numPages()),
                header.dataFileNumPages(),
                header.databaseId(),
                header.storageVersion(),
                header.headerFormatVersion()),
            new DatabaseHeader(
                catalog,
                new PageRange(metadata.startPageIdx(), metadata.numPages() + 1),
                header.dataFileNumPages(),
                header.databaseId(),
                header.storageVersion(),
                header.headerFormatVersion()),
            new DatabaseHeader(
                catalog,
                metadata,
                header.dataFileNumPages() + 3,
                header.databaseId(),
                header.storageVersion(),
                header.headerFormatVersion()),
            new DatabaseHeader(
                new PageRange(catalog.startPageIdx(), catalog.numPages() + 1),
                metadata,
                header.dataFileNumPages() - 961,
                header.databaseId(),
                header.storageVersion(),
                header.headerFormatVersion()));
    assertTrue(header.dataFileNumPages() > 961, "the compensating change stays in range");
    for (DatabaseHeader other : checkpointed) {
      assertNotEquals(tag, PlannerStatisticsCollector.snapshotIdOf(other), other.toString());
    }
    assertEquals(
        tag,
        PlannerStatisticsCollector.snapshotIdOf(
            new DatabaseHeader(
                catalog,
                metadata,
                header.dataFileNumPages(),
                header.databaseId(),
                header.storageVersion(),
                header.headerFormatVersion())));
  }

  @Test
  void aCollectionOverlappingARewriteCachesNothingAndLeavesTheDatabaseStale(@TempDir Path dir)
      throws IOException {
    Path copy = quietCopy(dir);
    try (OptimizerFixtureDatabase changing =
        OptimizerFixtureDatabase.openAt(copy, governor, scope)) {
      long baseline = governor.outstandingBytes();
      PlannerStatisticsCollector collector = rewritingCollector(changing, () -> rewritePage(copy));
      BoundStatement knows =
          changing.bind("MATCH (a:Person)-[:knows]->(b:Person) RETURN a.firstName");
      DatabaseChangedException changed =
          assertThrows(DatabaseChangedException.class, () -> collector.collect(knows));
      assertTrue(changed.firstDetection());
      assertEquals(2, collector.directionPasses(), "the degrees were read before the validation");
      assertEquals(0, collector.cachedTables(), "no table's statistics were cached");
      assertEquals(baseline, governor.outstandingBytes());
      assertEquals(1, changing.file.outstandingLeases());
      assertEquals(0, changing.pageCache.status().outstandingPins());
      assertEquals(List.of(), changing.file.drainLeakReports());
      assertTrue(changing.file.isStale());
    }
  }

  @Test
  void aCollectionOnAStaleDatabaseFailsBeforeReading(@TempDir Path dir) throws IOException {
    Path copy = quietCopy(dir);
    try (OptimizerFixtureDatabase changing =
        OptimizerFixtureDatabase.openAt(copy, governor, scope)) {
      rewritePage(copy);
      assertThrows(
          DatabaseChangedException.class,
          () -> changing.file.requireUnchanged(new byte[NativeFormat.PAGE_SIZE]));
      PlannerStatisticsCollector collector = rewritingCollector(changing, () -> {});
      long loads = changing.pageCache.status().loads();
      BoundStatement knows =
          changing.bind("MATCH (a:Person)-[:knows]->(b:Person) RETURN a.firstName");
      DatabaseChangedException stale =
          assertThrows(DatabaseChangedException.class, () -> collector.collect(knows));
      assertFalse(stale.firstDetection());
      assertEquals(0, collector.nodePasses());
      assertEquals(0, collector.directionPasses());
      assertEquals(0, collector.cachedTables());
      assertEquals(loads, changing.pageCache.status().loads(), "no statistics page was read");
    }
  }

  @Test
  void cachedStatisticsNeedNoReadOnAStaleDatabase(@TempDir Path dir) throws IOException {
    Path copy = quietCopy(dir);
    try (OptimizerFixtureDatabase changing =
        OptimizerFixtureDatabase.openAt(copy, governor, scope)) {
      PlannerStatisticsCollector collector = rewritingCollector(changing, () -> {});
      BoundStatement knows =
          changing.bind("MATCH (a:Person)-[:knows]->(b:Person) RETURN a.firstName");
      PlannerStatistics collected = collector.collect(knows);
      rewritePage(copy);
      assertThrows(
          DatabaseChangedException.class,
          () -> changing.file.requireUnchanged(new byte[NativeFormat.PAGE_SIZE]));
      long loads = changing.pageCache.status().loads();
      assertEquals(
          collected, collector.collect(knows), "validated when collected, before the change");
      assertEquals(loads, changing.pageCache.status().loads(), "no statistics page was read");
      BoundStatement uncached = changing.bind("MATCH (o:Organisation) RETURN o.name");
      assertThrows(DatabaseChangedException.class, () -> collector.collect(uncached));
    }
  }

  /** A copy of the optimizer fixture whose modification time lies an hour back. */
  private static Path quietCopy(Path dir) throws IOException {
    Path copy = dir.resolve("optimizer-db");
    Files.copy(NativeFixtures.optimizerDatabaseFile(), copy);
    Files.setLastModifiedTime(
        copy, FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1) - 7));
    return copy;
  }

  /** Rewrites one non-header page in place with its own bytes: the modification time moves. */
  private static void rewritePage(Path path) {
    try (FileChannel channel =
        FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      ByteBuffer page = ByteBuffer.allocate(NativeFormat.PAGE_SIZE);
      channel.read(page, NativeFormat.PAGE_SIZE);
      page.flip();
      channel.write(page, NativeFormat.PAGE_SIZE);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private PlannerStatisticsCollector rewritingCollector(
      OptimizerFixtureDatabase opened, Runnable afterCollectionReads) {
    return new PlannerStatisticsCollector(
        opened.file,
        opened.snapshot.catalog(),
        opened.metadata,
        opened.nodeTables,
        opened.relGroups,
        opened.collector.snapshotId(),
        governor,
        scope,
        PlannerStatisticsCollector.DEFAULT_LOCK_WAIT,
        afterCollectionReads);
  }

  private PlannerStatisticsCollector collector(
      StorageMetadata metadata, Catalog catalog, MemoryScope collectionScope) {
    return new PlannerStatisticsCollector(
        database.file,
        catalog,
        metadata,
        database.nodeTables,
        database.relGroups,
        database.collector.snapshotId(),
        governor,
        collectionScope);
  }

  /** The fixture metadata with register array {@code column} of {@code tableId} replaced. */
  private StorageMetadata withRegisters(long tableId, int column, byte[] registers) {
    List<StorageMetadata.NodeTableStorage> nodes = new ArrayList<>();
    for (StorageMetadata.NodeTableStorage storage : database.metadata.nodeTables()) {
      if (storage.tableId() != tableId) {
        nodes.add(storage);
        continue;
      }
      List<byte[]> replaced = new ArrayList<>(storage.stats().hyperLogLogs());
      replaced.set(column, registers);
      nodes.add(
          new StorageMetadata.NodeTableStorage(
              storage.tableId(),
              storage.nodeGroups(),
              new StorageMetadata.TableStatsMetadata(
                  storage.stats().cardinality(),
                  replaced,
                  storage.stats().ranges(),
                  storage.stats().sourceLocation()),
              storage.indexes(),
              storage.sourceLocation()));
    }
    return new StorageMetadata(
        nodes,
        database.metadata.relGroups(),
        database.metadata.pageManagerFreeRanges(),
        database.metadata.pageManagerOffset(),
        database.metadata.consumedBytes());
  }

  /**
   * Governor bytes are back at their baseline, the file holds only its page cache's lease, and no
   * page pin is outstanding or was closed while outstanding.
   */
  private void assertBalanced(long baselineBytes, String where) {
    assertEquals(baselineBytes, governor.outstandingBytes(), where);
    assertEquals(1, database.file.outstandingLeases(), where);
    assertEquals(0, database.pageCache.status().outstandingPins(), where);
    assertEquals(List.of(), database.file.drainLeakReports(), where);
  }
}
