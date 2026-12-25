package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.SelectionEdits;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.sort.IdListSort;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The worst-case optimal intersection: native {@code Intersect} ({@code
 * src/processor/operator/intersect/intersect.cpp}). Its children are the probe input and one
 * intersect build per key ({@link HashJoinBuild} in intersect mode), whose pipelines finish first.
 * Each build tuple holds the intersect node's IDs as a list sorted by table ID and offset.
 *
 * <p>For each probe tuple, whose keys are flat, the probe collects every build tuple of each key
 * and walks the cartesian product of those tuples, one per build. Per combination it intersects the
 * lists smallest first: for each run of equal IDs in the smallest list it finds the run of that ID
 * in every other list by a galloping search from that list's cursor, and emits the cross product of
 * the runs' positions (native pairs equal IDs one to one). Rows go into the intersect group, at
 * most its capacity per batch; the cursors and the product odometer persist across calls. A probe
 * tuple with a null key, a key without build tuples, or no common ID emits nothing.
 *
 * <p>Public as the located type of the {@code Intersect} support contract; constructed by the
 * mapper only.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the output vectors live in the
 * worker's intersect-group chunk, and every scratch array is worker-local, sized to the vector
 * capacity, except the per-key build-tuple arrays, which grow geometrically with the most build
 * tuples one key has.
 */
public final class Intersect implements PhysicalOperator {

  /**
   * How one build's columns reach the intersect group.
   *
   * @param key the probe position of the build's key
   * @param listIdColumn the intersect ID's column in the build's list group, or -1 when it is the
   *     flat payload column {@code flatIdColumn}
   * @param listOutputs the output position of each list-group column, the ID's included
   * @param flatOutputs the output position of each flat payload column, the ID's included
   */
  public record BuildSide(
      HashJoinBuild build,
      String keyName,
      DataPos key,
      int listIdColumn,
      int flatIdColumn,
      List<DataPos> listOutputs,
      List<DataPos> flatOutputs) {

    public BuildSide {
      if ((listIdColumn < 0) == (flatIdColumn < 0)) {
        throw new IllegalArgumentException("the intersect ID is a list or a flat payload column");
      }
      listOutputs = List.copyOf(listOutputs);
      flatOutputs = List.copyOf(flatOutputs);
    }
  }

  private final int id;
  private final PhysicalOperator probe;
  private final List<BuildSide> sides;
  private final String intersectName;
  private final DataPos idOutput;
  private final String sipDirection;
  private final int[] outputScope;
  private final int hash;

  public Intersect(
      int id,
      PhysicalOperator probe,
      List<BuildSide> sides,
      String intersectName,
      DataPos idOutput,
      String sipDirection,
      int[] outputScope) {
    if (sides.size() < 2) {
      throw new IllegalArgumentException("an intersect has at least two builds");
    }
    this.id = id;
    this.probe = probe;
    this.sides = List.copyOf(sides);
    this.intersectName = intersectName;
    this.idOutput = idOutput;
    this.sipDirection = sipDirection;
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.INTERSECT.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.INTERSECT;
  }

  /** The probe input first, then each build sink, whose pipelines are dependencies. */
  @Override
  public List<PhysicalOperator> children() {
    List<PhysicalOperator> children = new ArrayList<>();
    children.add(probe);
    for (BuildSide side : sides) {
      children.add(side.build());
    }
    return children;
  }

  @Override
  public int[] sharedStateReads() {
    int[] reads = new int[sides.size()];
    for (int b = 0; b < reads.length; b++) {
      reads[b] = sides.get(b).build().id();
    }
    return reads;
  }

  /** The intersect builds, in key order; their spilled tables load whole. */
  List<HashJoinBuild> builds() {
    List<HashJoinBuild> builds = new ArrayList<>();
    for (BuildSide side : sides) {
      builds.add(side.build());
    }
    return builds;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    HashTable[] tables = new HashTable[sides.size()];
    for (int b = 0; b < tables.length; b++) {
      HashJoinBuild build = sides.get(b).build();
      HashTable table = ((HashTable) worker.execution().sharedState(build.id())).probeTable();
      if (!table.isFinalized()) {
        throw new IllegalStateException(
            "intersect " + id + " started before build " + build.id() + " was finalized");
      }
      table.requireProbeKeys(Collections.nCopies(1, LogicalType.INTERNAL_ID));
      tables[b] = table;
    }
    return new State(worker, input, tables);
  }

  @Override
  public String describe() {
    List<String> keys = new ArrayList<>();
    List<String> builds = new ArrayList<>();
    for (BuildSide side : sides) {
      keys.add(side.keyName() + " at " + PhysicalPlan.positions(List.of(side.key())));
      builds.add("#" + side.build().id());
    }
    return intersectName
        + " -> "
        + PhysicalPlan.positions(List.of(idOutput))
        + " keys="
        + keys
        + " builds="
        + builds
        + " sip="
        + sipDirection;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  private final class State extends StreamingState {

    private final OperatorLocalState input;
    private final HashTable[] tables;
    private final DataChunk[] chunks;
    private final DataChunk[] keyChunks;
    private final ValueVector[] keyVectors;
    private final DataChunk output;
    private final int capacity;
    // Per build: the output vectors of its list and flat columns (null for an ID column another
    // build writes), and this worker's nested readers of the shared buffers.
    private final ValueVector[][] listVectors;
    private final ValueVector[][] flatVectors;
    private final NestedValues[][] listReaders;
    private final NestedValues[][] flatReaders;
    // Per build: the build tuples of the current key, and the odometer over them.
    private final long[][] matches;
    private final int[] matchCounts;
    private final int[] combination;
    // Per build: the current combination's list (buffer, start, length, ID column) and flat row.
    private final RowBuffer[] lists;
    private final long[] starts;
    private final int[] counts;
    private final int[] idColumns;
    private final RowBuffer[] flatBuffers;
    private final long[] flatRows;
    // Builds ordered by list length, smallest first, and the run state in each list.
    private final int[] order;
    private final int[] cursors;
    private final int[] runStarts;
    private final int[] runEnds;
    private final int[] digits;
    // Per build: the row references gathered into the next batch.
    private final long[][] listRowRefs;
    private final long[][] flatRowRefs;
    private boolean combinationOpen;
    private boolean listsDone;
    private boolean inRun;

    State(WorkerContext worker, OperatorLocalState input, HashTable[] tables) {
      super(id, worker);
      this.input = input;
      this.tables = tables;
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      int builds = sides.size();
      this.keyChunks = new DataChunk[builds];
      this.keyVectors = new ValueVector[builds];
      this.output = worker.chunk(idOutput.chunkPosition());
      this.capacity = output.capacity();
      this.listVectors = new ValueVector[builds][];
      this.flatVectors = new ValueVector[builds][];
      this.listReaders = new NestedValues[builds][];
      this.flatReaders = new NestedValues[builds][];
      this.listRowRefs = new long[builds][];
      this.flatRowRefs = new long[builds][];
      ValueVector ids = install(idOutput, VectorLayout.internalId(false));
      for (int b = 0; b < builds; b++) {
        BuildSide side = sides.get(b);
        keyChunks[b] = worker.chunk(side.key().chunkPosition());
        keyVectors[b] = keyChunks[b].vector(side.key().vectorPosition());
        List<VectorLayout> listLayouts =
            side.listIdColumn() >= 0 ? side.build().listLayouts().getFirst() : List.of();
        listVectors[b] =
            outputs(side.listOutputs(), listLayouts, b == 0 ? side.listIdColumn() : -1, ids);
        List<VectorLayout> flatLayouts = side.build().payloadLayouts();
        flatVectors[b] =
            outputs(side.flatOutputs(), flatLayouts, b == 0 ? side.flatIdColumn() : -1, ids);
        listReaders[b] = RowBuffer.readers(listLayouts, worker.governor());
        flatReaders[b] = RowBuffer.readers(flatLayouts, worker.governor());
        listRowRefs[b] = new long[capacity];
        flatRowRefs[b] = new long[capacity];
      }
      this.matches = new long[builds][1];
      this.matchCounts = new int[builds];
      this.combination = new int[builds];
      this.lists = new RowBuffer[builds];
      this.starts = new long[builds];
      this.counts = new int[builds];
      this.idColumns = new int[builds];
      this.flatBuffers = new RowBuffer[builds];
      this.flatRows = new long[builds];
      this.order = new int[builds];
      this.cursors = new int[builds];
      this.runStarts = new int[builds];
      this.runEnds = new int[builds];
      this.digits = new int[builds];
    }

    /**
     * The output vectors of one build buffer's columns: each column's own vector, the shared ID
     * vector for the column {@code idColumn} of the build that writes it, {@code null} for the ID
     * column of every other build.
     */
    private ValueVector[] outputs(
        List<DataPos> positions, List<VectorLayout> layouts, int idColumn, ValueVector ids) {
      ValueVector[] vectors = new ValueVector[positions.size()];
      for (int c = 0; c < vectors.length; c++) {
        DataPos position = positions.get(c);
        if (position.equals(idOutput)) {
          vectors[c] = c == idColumn ? ids : null;
        } else {
          vectors[c] = install(position, layouts.get(c));
        }
      }
      return vectors;
    }

    /** Allocates an output vector in the worker scope; the chunk closes it with the task. */
    private ValueVector install(DataPos position, VectorLayout layout) {
      DataChunk chunk = worker.chunk(position.chunkPosition());
      ValueVector vector =
          ValueVector.allocate(
              layout, chunk.capacity(), chunk.state(), worker.governor(), worker.scope());
      try {
        chunk.setVector(position.vectorPosition(), vector);
      } catch (RuntimeException | Error failure) {
        vector.close();
        throw failure;
      }
      return vector;
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      for (int b = 0; b < listReaders.length; b++) {
        if (listReaders[b] != null) {
          failure = RowBuffer.closeReaders(listReaders[b], failure);
        }
        if (flatReaders[b] != null) {
          failure = RowBuffer.closeReaders(flatReaders[b], failure);
        }
      }
      if (failure != null) {
        throw failure;
      }
    }

    @Override
    public boolean next() {
      while (true) {
        if (combinationOpen) {
          if (!listsDone) {
            int rows = fill();
            if (rows > 0) {
              emit(rows);
              return true;
            }
          }
          if (nextCombination()) {
            openCombination();
          } else {
            combinationOpen = false;
          }
          continue;
        }
        if (!input.getNextTuple()) {
          return false;
        }
        if (collectMatches()) {
          Arrays.fill(combination, 0);
          openCombination();
          combinationOpen = true;
        }
      }
    }

    /**
     * Reads every flat key and collects each build's tuples of it; false when a key is null or a
     * build has no tuple of it.
     */
    private boolean collectMatches() {
      for (int b = 0; b < keyVectors.length; b++) {
        int position = keyChunks[b].state().selection().lastPosition();
        VectorView view = keyVectors[b].view();
        if (view.mayHaveNulls() && !view.isValid(position)) {
          return false;
        }
        profile.add(QueryProfile.Metric.PROBE_ROWS, operatorId, 1);
        if (!collect(b, view.tableIdAt(position), view.offsetAt(position))) {
          return false;
        }
      }
      return true;
    }

    /** Collects build {@code b}'s tuples of the key; false when there are none. */
    private boolean collect(int b, long tableId, long offset) {
      HashTable table = tables[b];
      matchCounts[b] = 0;
      switch (table.variant()) {
        case EMPTY -> {}
        case DIRECT -> {
          long entry = table.directEntry(tableId, offset);
          if (entry >= 0) {
            addMatch(b, entry);
          }
        }
        case CHAINED -> {
          long keyHash = HashDefinitions.hashInternalId(tableId, offset);
          for (long entry = table.first(keyHash); entry >= 0; entry = table.next(entry)) {
            if (table.hash(entry) == keyHash
                && table.keyOffset(0, entry) == offset
                && table.keyTableId(0, entry) == tableId) {
              addMatch(b, entry);
            }
          }
        }
        case RUNS -> throw new IllegalStateException("an intersect build is never runs");
      }
      return matchCounts[b] > 0;
    }

    private void addMatch(int b, long entry) {
      if (matchCounts[b] == matches[b].length) {
        matches[b] = Arrays.copyOf(matches[b], matches[b].length * 2);
      }
      matches[b][matchCounts[b]++] = entry;
    }

    /** Advances the odometer over build tuples, the last build fastest; false past the end. */
    private boolean nextCombination() {
      for (int b = combination.length - 1; b >= 0; b--) {
        if (++combination[b] < matchCounts[b]) {
          return true;
        }
        combination[b] = 0;
      }
      return false;
    }

    /** Points each build's list at its current tuple and orders the builds by list length. */
    private void openCombination() {
      for (int b = 0; b < lists.length; b++) {
        HashTable table = tables[b];
        long entry = matches[b][combination[b]];
        BuildSide side = sides.get(b);
        flatBuffers[b] = flatVectors[b].length > 0 ? table.payloads(entry) : null;
        flatRows[b] = table.localRow(entry);
        if (side.listIdColumn() >= 0) {
          lists[b] = table.list(0, entry);
          starts[b] = table.listStart(0, entry);
          counts[b] = table.listCount(0, entry);
          idColumns[b] = side.listIdColumn();
        } else {
          lists[b] = flatBuffers[b];
          starts[b] = flatRows[b];
          counts[b] = 1;
          idColumns[b] = side.flatIdColumn();
        }
        cursors[b] = 0;
        int i = b;
        while (i > 0 && counts[order[i - 1]] > counts[b]) {
          order[i] = order[i - 1];
          i--;
        }
        order[i] = b;
      }
      listsDone = false;
      inRun = false;
    }

    /**
     * Writes the next rows of the current combination's intersection into the row references, at
     * most one batch; sets {@link #listsDone} once the intersection is exhausted.
     */
    private int fill() {
      int rows = 0;
      int last = order.length - 1;
      while (rows < capacity) {
        if (!inRun) {
          if (!findRun()) {
            listsDone = true;
            break;
          }
          inRun = true;
          for (int b = 0; b < digits.length; b++) {
            digits[b] = runStarts[b];
          }
        }
        for (int b = 0; b < digits.length; b++) {
          listRowRefs[b][rows] = starts[b] + digits[b];
          flatRowRefs[b][rows] = flatRows[b];
        }
        rows++;
        int k = last;
        while (k >= 0 && ++digits[k] == runEnds[k]) {
          digits[k] = runStarts[k];
          k--;
        }
        if (k < 0) {
          inRun = false;
          for (int b = 0; b < cursors.length; b++) {
            cursors[b] = runEnds[b];
          }
        }
      }
      return rows;
    }

    /**
     * Finds the next ID present in every list from the cursors, with its run in each list; false
     * when some list is exhausted.
     */
    private boolean findRun() {
      int smallest = order[0];
      int count = counts[smallest];
      while (cursors[smallest] < count) {
        int start = cursors[smallest];
        long tableId = tableIdAt(smallest, start);
        long offset = offsetAt(smallest, start);
        int end = runEnd(smallest, start, tableId, offset);
        boolean everywhere = true;
        for (int i = 1; i < order.length; i++) {
          int b = order[i];
          int found = gallop(b, cursors[b], tableId, offset);
          cursors[b] = found;
          if (found == counts[b]) {
            return false;
          }
          if (tableIdAt(b, found) != tableId || offsetAt(b, found) != offset) {
            everywhere = false;
            break;
          }
          runStarts[b] = found;
          runEnds[b] = runEnd(b, found, tableId, offset);
        }
        if (everywhere) {
          runStarts[smallest] = start;
          runEnds[smallest] = end;
          return true;
        }
        cursors[smallest] = end;
      }
      return false;
    }

    /** The end of the run of the ID at {@code from} in build {@code b}'s list. */
    private int runEnd(int b, int from, long tableId, long offset) {
      int end = from + 1;
      while (end < counts[b] && offsetAt(b, end) == offset && tableIdAt(b, end) == tableId) {
        end++;
      }
      return end;
    }

    /**
     * The first position at or after {@code from} in build {@code b}'s list whose ID is not less
     * than the given one: an exponential search from {@code from}, then a binary search.
     */
    private int gallop(int b, int from, long tableId, long offset) {
      int count = counts[b];
      if (from >= count || !less(b, from, tableId, offset)) {
        return from;
      }
      // Invariant: the ID at low is less than the target; the answer lies in (low, high].
      int low = from;
      int step = 1;
      int high = from + 1;
      while (high < count && less(b, high, tableId, offset)) {
        low = high;
        step <<= 1;
        high = (int) Math.min((long) from + step, count);
      }
      while (high - low > 1) {
        int middle = (low + high) >>> 1;
        if (less(b, middle, tableId, offset)) {
          low = middle;
        } else {
          high = middle;
        }
      }
      return high;
    }

    private boolean less(int b, int position, long tableId, long offset) {
      return IdListSort.less(tableIdAt(b, position), offsetAt(b, position), tableId, offset);
    }

    private long tableIdAt(int b, int position) {
      return lists[b].tableIdAt(starts[b] + position, idColumns[b]);
    }

    private long offsetAt(int b, int position) {
      return lists[b].offsetAt(starts[b] + position, idColumns[b]);
    }

    /** Gathers the batch's rows of every build into the intersect group. */
    private void emit(int rows) {
      output.reset(rows);
      long copied = 0;
      for (int b = 0; b < lists.length; b++) {
        if (sides.get(b).listIdColumn() >= 0) {
          copied += lists[b].copyRows(listRowRefs[b], 0, rows, listVectors[b], 0, listReaders[b]);
        }
        if (flatVectors[b].length > 0) {
          copied +=
              flatBuffers[b].copyRows(flatRowRefs[b], 0, rows, flatVectors[b], 0, flatReaders[b]);
        }
      }
      profile.add(QueryProfile.Metric.MATCHES, operatorId, rows);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, rows);
      profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
    }
  }
}
