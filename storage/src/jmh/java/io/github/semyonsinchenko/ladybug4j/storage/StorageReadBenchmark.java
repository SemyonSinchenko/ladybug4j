package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.IndexProbeContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Native read-path smoke cases over the mid-scale fixture, one output batch per operation:
 * node-column scans of a bit-packed INT64, a nullable DATE, and a dictionary STRING column; CSR
 * expansion of a batch-spanning hub and of a sparse bound set; and a range count over one bound
 * batch; and a warm shared-cache case in which two scan states, as two queries would, alternate
 * batches over the same column. Every scan reads through one shared {@link BufferManager}. The
 * auxiliary counters report page reads (each a positioned read syscall), DECODE-copied bytes, and
 * operations for the iteration, so per-operation values are the counter divided by {@code ops}; the
 * GC profiler reports B/op.
 *
 * <p>The rebuilt-lookup cases open the index fixture with the native index gates closed, warm its
 * rebuilt {@code _PK} indexes, and then perform one primary-key lookup per operation through one
 * read context, cycling over every key of the table.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class StorageReadBenchmark {

  private static final long[] SPARSE = {3, 4099, 70_001, 150_005, 299_999};

  /** Per-iteration totals; divide by {@code ops} for per-operation values. */
  @State(Scope.Thread)
  @AuxCounters(AuxCounters.Type.EVENTS)
  public static class Counters {
    public long pageReads;
    public long copiedBytes;
    public long ops;

    @Setup(Level.Iteration)
    public void clear() {
      pageReads = 0;
      copiedBytes = 0;
      ops = 0;
    }
  }

  /** A warm rebuilt {@code _PK} index of the INT64 and the STRING primary-key tables. */
  @State(Scope.Thread)
  public static class RebuiltIndexes {
    private static final String[] STRING_KEYS = {"alpha", "beta", "gamma", "delta"};
    private static final int PERSON_ROWS = 400;

    private PageFile file;
    private BufferManager pageCache;
    private IndexStore store;
    private MemoryScope scope;
    // Typed as the seam the lookup operators call through.
    private NodeTableSource person;
    private NodeTableSource stringPk;
    private IndexProbeContext context;
    private ValueVector int64Keys;
    private ValueVector stringKeys;
    private int int64Position;
    private int stringPosition;

    @Setup(Level.Trial)
    public void setUp() {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      scope = MemoryScope.create("rebuilt-index-benchmark", ScopeRole.WORKER);
      file = PageFile.open(fixtureRoot().resolve("fixtures/native-v49/indexes/index-db"));
      MemoryManager memory = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(30));
      pageCache = new BufferManager(file, memory);
      memory.registerEvictor(MemoryPool.PAGE_CACHE, pageCache);
      byte[] pageZero;
      try (PageFile.Lease lease = file.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      Catalog catalog = CatalogReader.read(file, header);
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      Map<Long, NodeTable> tables = new LinkedHashMap<>();
      for (CatalogEntry entry : catalog.nodeTables()) {
        for (StorageMetadata.NodeTableStorage storage : metadata.nodeTables()) {
          if (storage.tableId() == entry.oid().value()) {
            tables.put(entry.oid().value(), NodeTable.open(entry, storage, pageCache));
          }
        }
      }
      store =
          IndexStore.open(
              file.acquireReadSnapshot(),
              catalog,
              metadata,
              tables,
              governor,
              scope,
              IndexCapabilities.CLOSED);
      person = tables.get(catalog.tableByName("Person").oid().value());
      stringPk = tables.get(catalog.tableByName("StringPk").oid().value());
      context = person.newIndexReadContext(new GovernedMemory(governor, scope));
      DataChunkState int64State = DataChunkState.create(PERSON_ROWS, governor, scope);
      int64Keys =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, false), PERSON_ROWS, int64State, governor, scope);
      for (int i = 0; i < PERSON_ROWS; i++) {
        int64Keys.setLong(i, i + 1);
      }
      int64Keys.setBaseAndCount(0, PERSON_ROWS);
      DataChunkState stringState = DataChunkState.create(STRING_KEYS.length, governor, scope);
      stringKeys =
          ValueVector.allocate(
              VectorLayout.utf8(false), STRING_KEYS.length, stringState, governor, scope);
      for (int i = 0; i < STRING_KEYS.length; i++) {
        stringKeys.appendUtf8(i, STRING_KEYS[i].getBytes(StandardCharsets.UTF_8));
      }
      stringKeys.setBaseAndCount(0, STRING_KEYS.length);
      if (person.lookupPrimaryKey(int64Keys, 0, context) != 0
          || stringPk.lookupPrimaryKey(stringKeys, 0, context) != 0
          || person.indexDescriptor("_PK").effectiveMode() != IndexAccessMode.REBUILT
          || stringPk.indexDescriptor("_PK").effectiveMode() != IndexAccessMode.REBUILT) {
        throw new IllegalStateException("rebuilt _PK indexes did not warm up as expected");
      }
    }

    @TearDown(Level.Trial)
    public void tearDown() {
      int64Keys.close();
      stringKeys.close();
      context.close();
      store.close();
      scope.close();
      pageCache.close();
      file.close();
    }
  }

  private PageFile file;
  private BufferManager pageCache;
  private MemoryScope scope;
  private NodeTableScanState int64Scan;
  private NodeTableScanState warmScan;
  private NodeTableScanState warmPeerScan;
  private DataChunk warmChunk;
  private boolean warmPeerTurn;
  private NodeTableScanState dateScan;
  private NodeTableScanState stringScan;
  private DataChunk int64Chunk;
  private DataChunk dateChunk;
  private DataChunk stringChunk;
  private RelTableScanState hubScan;
  private RelTableScanState sparseScan;
  private RelTableScanState countScan;
  private DataChunk hubBoundChunk;
  private DataChunk sparseBoundChunk;
  private ValueVector hubBound;
  private ValueVector sparseBound;
  private DataChunk relChunk;

  @Setup(Level.Trial)
  public void setUp() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("storage-read-benchmark", ScopeRole.WORKER);
    file = PageFile.open(fixture());
    MemoryManager memory = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(30));
    pageCache = new BufferManager(file, memory);
    memory.registerEvictor(MemoryPool.PAGE_CACHE, pageCache);
    byte[] pageZero;
    try (PageFile.Lease lease = file.leaseHeaderPage()) {
      pageZero = lease.readPage(0);
    }
    DatabaseHeader header =
        DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
    Catalog catalog = CatalogReader.read(file, header);
    StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
    NodeTable person = nodeTable(catalog, metadata, "Person");
    ReadSnapshot snapshot = file.acquireReadSnapshot();
    int64Scan = person.scan(snapshot, List.of(columnId(person, "creationDate")), governor, scope);
    dateScan = person.scan(snapshot, List.of(columnId(person, "birthday")), governor, scope);
    stringScan = person.scan(snapshot, List.of(columnId(person, "city")), governor, scope);
    int64Chunk = chunk(int64Scan.vectorLayouts(), governor);
    warmScan = person.scan(snapshot, List.of(columnId(person, "creationDate")), governor, scope);
    warmPeerScan =
        person.scan(snapshot, List.of(columnId(person, "creationDate")), governor, scope);
    warmChunk = chunk(warmScan.vectorLayouts(), governor);
    dateChunk = chunk(dateScan.vectorLayouts(), governor);
    stringChunk = chunk(stringScan.vectorLayouts(), governor);

    Map<Long, Long> nodeRows = new LinkedHashMap<>();
    for (StorageMetadata.NodeTableStorage nodeTable : metadata.nodeTables()) {
      nodeRows.put(nodeTable.tableId(), nodeTable.declaredCardinality());
    }
    RelTable knows = relTable(catalog, metadata, nodeRows, "KNOWS");
    List<Integer> projection = List.of(0, 1, 2);
    hubScan = knows.scan(snapshot, RelDirection.FWD, projection, governor, scope);
    sparseScan = knows.scan(snapshot, RelDirection.FWD, projection, governor, scope);
    countScan = knows.scan(snapshot, RelDirection.FWD, List.of(0), governor, scope);
    relChunk =
        chunk(
            List.of(
                VectorLayout.internalId(),
                VectorLayout.internalId(),
                Column.layoutOf(knows.columnType(2), "KNOWS", 2, knows.columnName(2))),
            governor);
    hubBoundChunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    sparseBoundChunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    hubBound = bound(hubBoundChunk, knows.srcTableId(), new long[] {7}, governor);
    sparseBound = bound(sparseBoundChunk, knows.srcTableId(), SPARSE, governor);
    hubScan.init(hubBound);
    sparseScan.init(sparseBound);
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    for (AutoCloseable closeable :
        new AutoCloseable[] {
          int64Scan,
          warmScan,
          warmPeerScan,
          warmChunk,
          dateScan,
          stringScan,
          hubScan,
          sparseScan,
          countScan,
          int64Chunk,
          dateChunk,
          stringChunk,
          relChunk,
          hubBoundChunk,
          sparseBoundChunk
        }) {
      try {
        closeable.close();
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
    scope.close();
    pageCache.close();
    file.close();
  }

  private static Path fixture() {
    return fixtureRoot().resolve("fixtures/native-v49/mid-scale/mid-scale-db");
  }

  private static Path fixtureRoot() {
    Path dir = Path.of("").toAbsolutePath();
    while (dir != null && !Files.isDirectory(dir.resolve("fixtures/native-v49/mid-scale"))) {
      dir = dir.getParent();
    }
    if (dir == null) {
      throw new IllegalStateException("cannot locate fixtures/native-v49");
    }
    return dir;
  }

  private NodeTable nodeTable(Catalog catalog, StorageMetadata metadata, String name) {
    CatalogEntry entry = catalog.tableByName(name);
    for (StorageMetadata.NodeTableStorage storage : metadata.nodeTables()) {
      if (storage.tableId() == entry.oid().value()) {
        return NodeTable.open(entry, storage, pageCache);
      }
    }
    throw new IllegalStateException("no node table " + name);
  }

  private RelTable relTable(
      Catalog catalog, StorageMetadata metadata, Map<Long, Long> nodeRows, String name) {
    CatalogEntry entry = catalog.tableByName(name);
    for (StorageMetadata.RelGroupStorage storage : metadata.relGroups()) {
      if (storage.groupId() == entry.oid().value()) {
        return RelGroup.open(entry, storage, pageCache, nodeRows, catalog.tableEntriesById())
            .tables()
            .get(0);
      }
    }
    throw new IllegalStateException("no relationship table " + name);
  }

  private static int columnId(NodeTable table, String name) {
    for (int id = 0; id < table.columnCount(); id++) {
      if (table.columnName(id).equals(name)) {
        return id;
      }
    }
    throw new IllegalStateException("no column " + name);
  }

  private DataChunk chunk(List<VectorLayout> layouts, MemoryGovernor governor) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    for (int slot = 0; slot < layouts.size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              layouts.get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  private ValueVector bound(DataChunk chunk, long tableId, long[] nodes, MemoryGovernor governor) {
    ValueVector ids =
        ValueVector.allocate(
            VectorLayout.internalId(), chunk.capacity(), chunk.state(), governor, scope);
    chunk.setVector(0, ids);
    chunk.reset(nodes.length);
    for (int i = 0; i < nodes.length; i++) {
      ids.setId(i, new InternalId(tableId, nodes[i]));
    }
    return ids;
  }

  private static int nodeBatch(NodeTableScanState scan, DataChunk chunk, Counters counters) {
    long reads = scan.metrics().pagesRead();
    long copied = scan.metrics().bytesCopied(CopyReason.DECODE);
    if (!scan.next(chunk)) {
      scan.restart();
      scan.next(chunk);
    }
    counters.pageReads += scan.metrics().pagesRead() - reads;
    counters.copiedBytes += scan.metrics().bytesCopied(CopyReason.DECODE) - copied;
    counters.ops++;
    return chunk.rowCount();
  }

  private int relBatch(RelTableScanState scan, ValueVector bound, Counters counters) {
    long reads = scan.metrics().pagesRead();
    long copied = scan.metrics().bytesCopied(CopyReason.DECODE);
    int produced = scan.next(relChunk);
    if (produced < 0) {
      scan.init(bound);
      produced = scan.next(relChunk);
    }
    counters.pageReads += scan.metrics().pagesRead() - reads;
    counters.copiedBytes += scan.metrics().bytesCopied(CopyReason.DECODE) - copied;
    counters.ops++;
    return produced;
  }

  @Benchmark
  public int nodeScanBitpackedInt64(Counters counters) {
    return nodeBatch(int64Scan, int64Chunk, counters);
  }

  /**
   * Two scan states alternate batches over one column: each batch's pages were loaded by the other
   * state's pass, so after warm-up they come from the shared cache without a file read.
   */
  @Benchmark
  public int nodeScanWarmSharedCache(Counters counters) {
    warmPeerTurn = !warmPeerTurn;
    return nodeBatch(warmPeerTurn ? warmPeerScan : warmScan, warmChunk, counters);
  }

  @Benchmark
  public int nodeScanNullableDate(Counters counters) {
    return nodeBatch(dateScan, dateChunk, counters);
  }

  @Benchmark
  public int nodeScanDictionaryString(Counters counters) {
    return nodeBatch(stringScan, stringChunk, counters);
  }

  @Benchmark
  public int csrExpandHub(Counters counters) {
    return relBatch(hubScan, hubBound, counters);
  }

  @Benchmark
  public int csrExpandSparse(Counters counters) {
    return relBatch(sparseScan, sparseBound, counters);
  }

  @Benchmark
  public long csrRangeCount(Counters counters) {
    long reads = countScan.metrics().pagesRead();
    long count = countScan.count(20_000, 20_000 + Limits.DEFAULT_VECTOR_CAPACITY);
    counters.pageReads += countScan.metrics().pagesRead() - reads;
    counters.ops++;
    return count;
  }

  @Benchmark
  public long rebuiltPrimaryLookupInt64(RebuiltIndexes indexes) {
    int position = indexes.int64Position;
    indexes.int64Position = position + 1 == RebuiltIndexes.PERSON_ROWS ? 0 : position + 1;
    return indexes.person.lookupPrimaryKey(indexes.int64Keys, position, indexes.context);
  }

  @Benchmark
  public long rebuiltPrimaryLookupString(RebuiltIndexes indexes) {
    int position = indexes.stringPosition;
    indexes.stringPosition = position + 1 == RebuiltIndexes.STRING_KEYS.length ? 0 : position + 1;
    return indexes.stringPk.lookupPrimaryKey(indexes.stringKeys, position, indexes.context);
  }
}
