package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeSlot;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.SeedDegrees;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableScanState;
import io.github.semyonsinchenko.ladybug4j.storage.RelTable;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;

/**
 * The exact degrees of the nodes that equality conjuncts with literal values pin a pattern node to
 * ({@link SeedDegrees}), for {@code DegreeMomentEstimates}: one scan of the conjuncts' columns over
 * a node table of at most {@link #SCAN_ROWS} rows, then one degree read per matching node and
 * stored direction. More than {@link #MAX_NODES} matches, none, or a larger table give no seeds.
 *
 * <p>Ownership: the scan state and its chunk live in a worker scope of their own under the
 * collector's scope and are released before {@link #sample} returns, on failure too.
 */
final class SeedDegreeSampler {

  /** The largest node table a sample scans. */
  static final long SCAN_ROWS = 1L << 20;

  /** The most matching nodes whose degrees a sample reads. */
  static final int MAX_NODES = 64;

  private static final int BATCH_ROWS = 2048;

  private SeedDegreeSampler() {}

  /** One equality conjunct: a stored column equal to a string or to an integer. */
  record Equality(String predicate, int columnId, byte[] utf8, long integer) {
    static Equality string(String predicate, int columnId, byte[] utf8) {
      return new Equality(predicate, columnId, utf8.clone(), 0);
    }

    static Equality integer(String predicate, int columnId, long value) {
      return new Equality(predicate, columnId, null, value);
    }

    boolean isString() {
      return utf8 != null;
    }
  }

  /** One stored direction of a relationship table bound to the node's table, and its slot. */
  record Source(RelTable table, RelDirection direction, DegreeSlot slot) {}

  /**
   * The seed degrees of pattern node {@code nodeId} of {@code table} under {@code equalities}, or
   * empty when the table is too large, no node or more than {@link #MAX_NODES} nodes match.
   *
   * @throws CancellationException when {@code scope} is closed or the thread is interrupted;
   *     checked once per batch
   */
  static Optional<SeedDegrees> sample(
      String nodeId,
      NodeTable table,
      List<Equality> equalities,
      List<Source> sources,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope) {
    if (equalities.isEmpty() || table.cardinality() > SCAN_ROWS) {
      return Optional.empty();
    }
    long[] matches = new long[MAX_NODES];
    int found = matches(table, equalities, matches, snapshot, governor, scope);
    if (found <= 0) {
      return Optional.empty();
    }
    Map<DegreeSlot, Long> sums = new HashMap<>();
    for (Source source : sources) {
      long sum = 0;
      for (int i = 0; i < found; i++) {
        sum += source.table().degree(snapshot, governor, source.direction(), matches[i]);
      }
      sums.merge(source.slot(), sum, Long::sum);
    }
    List<String> predicates = new ArrayList<>();
    for (Equality equality : equalities) {
      predicates.add(equality.predicate());
    }
    return Optional.of(new SeedDegrees(nodeId, predicates, found, sums));
  }

  /**
   * Fills {@code out} with the visible offsets matching every equality and returns their count, or
   * -1 when more than {@code out.length} match.
   */
  private static int matches(
      NodeTable table,
      List<Equality> equalities,
      long[] out,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope parent) {
    List<Integer> columns = new ArrayList<>();
    columns.add(NodeTable.INTERNAL_ID_COLUMN_ID);
    for (Equality equality : equalities) {
      columns.add(equality.columnId());
    }
    checkCancelled(parent);
    MemoryScope scanScope = parent.createChild("seed-degree-sample", ScopeRole.WORKER);
    NodeTableScanState scan = null;
    DataChunk chunk = null;
    try {
      scan = table.scan(snapshot, columns, governor, scanScope);
      chunk = DataChunk.create(BATCH_ROWS, governor, scanScope);
      for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
        chunk.setVector(
            slot,
            ValueVector.allocate(
                scan.vectorLayouts().get(slot),
                chunk.capacity(),
                chunk.state(),
                governor,
                scanScope));
      }
      int count = 0;
      while (scan.next(chunk)) {
        checkCancelled(parent);
        count = matchBatch(table, chunk, equalities, out, count);
        if (count < 0) {
          return -1;
        }
      }
      return count;
    } finally {
      try {
        if (chunk != null) {
          chunk.close();
        }
        if (scan != null) {
          scan.close();
        }
      } finally {
        scanScope.close();
      }
    }
  }

  private static int matchBatch(
      NodeTable table, DataChunk chunk, List<Equality> equalities, long[] out, int count) {
    int rows = chunk.rowCount();
    VectorView ids = chunk.vector(0).view();
    for (int row = 0; row < rows; row++) {
      if (!matchesRow(chunk, equalities, row)) {
        continue;
      }
      long offset = ids.offsetAt(row);
      if (!table.isVisible(offset)) {
        continue;
      }
      if (count == out.length) {
        return -1;
      }
      out[count++] = offset;
    }
    return count;
  }

  private static boolean matchesRow(DataChunk chunk, List<Equality> equalities, int row) {
    for (int e = 0; e < equalities.size(); e++) {
      Equality equality = equalities.get(e);
      ValueVector values = chunk.vector(e + 1);
      if (values.isNull(row)) {
        return false;
      }
      if (equality.isString()) {
        if (!sameBytes(values.utf8Bytes(row), equality.utf8())) {
          return false;
        }
      } else if (values.getLong(row) != equality.integer()) {
        return false;
      }
    }
    return true;
  }

  private static boolean sameBytes(MemorySegment bytes, byte[] expected) {
    if (bytes.byteSize() != expected.length) {
      return false;
    }
    for (int i = 0; i < expected.length; i++) {
      if (bytes.get(ValueLayout.JAVA_BYTE, i) != expected[i]) {
        return false;
      }
    }
    return true;
  }

  private static void checkCancelled(MemoryScope scope) {
    if (scope.isClosed() || Thread.currentThread().isInterrupted()) {
      throw new CancellationException("planner statistics scope closed during a seed sample");
    }
  }
}
