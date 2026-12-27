package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The page-access probe (the measurement that chose pooled frames over mapped windows): in one
 * fresh JVM, fully scans every node table and expands every relationship direction of the mid-scale
 * fixture once as warmup and then a fixed number of timed times, and prints one JSON line with the
 * page reads (frame misses), the per-run wall times and their median, the peak {@code
 * RssAnon}/{@code RssFile} growth from {@code /proc/self/status} sampled while scan states are
 * open, and a digest of the decoded result. Run through {@code ./gradlew :storage:pageAccessProbe};
 * it is a bounded local smoke measurement, not a benchmark.
 */
final class PageAccessProbe {

  private static long peakAnonKb;
  private static long peakFileKb;

  private PageAccessProbe() {}

  /** Samples RSS while scan states (and so their frames or mappings) are still open. */
  private static void samplePeak() {
    try {
      long[] now = rss();
      peakAnonKb = Math.max(peakAnonKb, now[0]);
      peakFileKb = Math.max(peakFileKb, now[1]);
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  public static void main(String[] args) throws IOException {
    int runs = args.length > 0 ? Integer.parseInt(args[0]) : 5;
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open()) {
      long[] before = rss();
      peakAnonKb = before[0];
      peakFileKb = before[1];
      MemoryMetrics memoryMetrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(1L << 30, memoryMetrics);
      long[] warm = workload(opened, governor);
      long[] millis = new long[runs];
      long reads = 0;
      for (int run = 0; run < runs; run++) {
        long start = System.nanoTime();
        long[] result = workload(opened, governor);
        millis[run] = (System.nanoTime() - start) / 1_000_000;
        if (result[0] != warm[0] || result[1] != warm[1]) {
          throw new IllegalStateException("probe runs disagree");
        }
        reads += result[2];
      }
      long[] after = {peakAnonKb, peakFileKb};
      long[] sorted = millis.clone();
      Arrays.sort(sorted);
      long fileBytes = Files.size(MidScaleFixtures.root().resolve("mid-scale-db"));
      System.out.println(
          "{\"mechanism\":\"pool\",\"runs\":"
              + runs
              + ",\"readsPerRun\":"
              + reads / runs
              + ",\"millis\":"
              + Arrays.toString(millis)
              + ",\"medianMillis\":"
              + sorted[runs / 2]
              + ",\"peakRssAnonDeltaKb\":"
              + (after[0] - before[0])
              + ",\"peakRssFileDeltaKb\":"
              + (after[1] - before[1])
              + ",\"fixtureBytes\":"
              + fileBytes
              + ",\"rowsPlusChildren\":"
              + warm[0]
              + ",\"digest\":"
              + Long.toUnsignedString(warm[1])
              + "}");
    }
  }

  /** One full workload; returns rows plus children, a value digest, and page reads. */
  private static long[] workload(MidScaleFixtures.Opened opened, MemoryGovernor governor) {
    long total = 0;
    long digest = 0;
    long reads = 0;
    try (MemoryScope scope = MemoryScope.create("page-access-probe", ScopeRole.QUERY)) {
      for (String name : List.of("Person", "Comment")) {
        NodeTable table = opened.nodeTable(name);
        List<Integer> projection = new ArrayList<>();
        projection.add(NodeTable.INTERNAL_ID_COLUMN_ID);
        for (int id = 0; id < table.columnCount(); id++) {
          projection.add(id);
        }
        try (NodeTableScanState scan =
                table.scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
            DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
          for (int slot = 0; slot < projection.size(); slot++) {
            chunk.setVector(
                slot,
                ValueVector.allocate(
                    scan.vectorLayouts().get(slot),
                    chunk.capacity(),
                    chunk.state(),
                    governor,
                    scope));
          }
          while (scan.next(chunk)) {
            total += chunk.rowCount();
            digest = digest * 31 + chunk.vector(1).view().getLong(chunk.rowCount() - 1);
          }
          reads += scan.metrics().pagesRead();
          samplePeak();
        }
      }
      for (String name : List.of("KNOWS", "HAS_CREATOR")) {
        RelTable table = opened.relTable(name);
        for (RelDirection direction : table.storedDirections()) {
          long[] counts = expandAll(opened, table, direction, governor, scope);
          total += counts[0];
          digest = digest * 31 + counts[1];
          reads += counts[2];
        }
      }
    }
    return new long[] {total, digest, reads};
  }

  private static long[] expandAll(
      MidScaleFixtures.Opened opened,
      RelTable table,
      RelDirection direction,
      MemoryGovernor governor,
      MemoryScope scope) {
    long boundTableId = direction == RelDirection.FWD ? table.srcTableId() : table.dstTableId();
    long boundRows = opened.nodeRows().get(boundTableId);
    List<Integer> projection = new ArrayList<>();
    for (int id = 0; id < table.columnCount(); id++) {
      projection.add(id);
    }
    long children = 0;
    long digest = 0;
    try (RelTableScanState scan =
            table.scan(
                opened.file().acquireReadSnapshot(), direction, projection, governor, scope);
        DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      ValueVector ids =
          ValueVector.allocate(
              VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
      bound.setVector(0, ids);
      for (int slot = 0; slot < projection.size(); slot++) {
        int columnId = projection.get(slot);
        VectorLayout layout =
            columnId < 2
                ? VectorLayout.internalId()
                : Column.layoutOf(
                    table.columnType(columnId),
                    table.tableName(),
                    columnId,
                    table.columnName(columnId));
        out.setVector(
            slot, ValueVector.allocate(layout, out.capacity(), out.state(), governor, scope));
      }
      for (long from = 0; from < boundRows; from += Limits.DEFAULT_VECTOR_CAPACITY) {
        int count = (int) Math.min(Limits.DEFAULT_VECTOR_CAPACITY, boundRows - from);
        bound.reset(count);
        for (int i = 0; i < count; i++) {
          ids.setId(i, new InternalId(boundTableId, from + i));
        }
        scan.init(ids);
        int produced;
        while ((produced = scan.next(out)) >= 0) {
          children += produced;
          digest = digest * 31 + out.vector(0).view().offsetAt(produced - 1);
        }
      }
      samplePeak();
      return new long[] {children, digest, scan.metrics().pagesRead()};
    }
  }

  /** {@code RssAnon} and {@code RssFile} in KiB from {@code /proc/self/status}. */
  private static long[] rss() throws IOException {
    long anon = -1;
    long file = -1;
    for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
      if (line.startsWith("RssAnon:")) {
        anon = Long.parseLong(line.replaceAll("[^0-9]", ""));
      } else if (line.startsWith("RssFile:")) {
        file = Long.parseLong(line.replaceAll("[^0-9]", ""));
      }
    }
    return new long[] {anon, file};
  }
}
