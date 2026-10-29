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
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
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
 * Stage-16 native read-path smoke cases over the mid-scale fixture, one output batch per operation:
 * node-column scans of a bit-packed INT64, a nullable DATE, and a dictionary STRING column; CSR
 * expansion of a batch-spanning hub and of a sparse bound set; and a range count over one bound
 * batch; and a warm shared-cache case in which two scan states, as two queries would, alternate
 * batches over the same column. Every scan reads through one shared {@link BufferManager}. The
 * auxiliary counters report page reads (each a positioned read syscall), DECODE-copied bytes, and
 * operations for the iteration, so per-operation values are the counter divided by {@code ops}; the
 * GC profiler reports B/op.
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
    Path dir = Path.of("").toAbsolutePath();
    while (dir != null && !Files.isDirectory(dir.resolve("fixtures/native-v47/mid-scale"))) {
      dir = dir.getParent();
    }
    if (dir == null) {
      throw new IllegalStateException("cannot locate fixtures/native-v47/mid-scale");
    }
    return dir.resolve("fixtures/native-v47/mid-scale/mid-scale-db");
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
}
