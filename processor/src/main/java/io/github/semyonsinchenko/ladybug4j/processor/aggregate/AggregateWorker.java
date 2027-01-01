package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.FusedUpdate;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSetDescriptor;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;

/**
 * The per-worker input side shared by the hash-aggregate and simple-aggregate sinks: native {@code
 * HashAggregate::executeInternal} and {@code SimpleAggregate::executeInternal} with {@code
 * updateAggState}.
 *
 * <p>Per batch, {@link #prepare} reads the key views, the tuples (each selected position of the
 * unflat key chunk, or one tuple when every key is flat or there is no key), and their combined key
 * hashes; a batch in which an unflat input chunk selects nothing is skipped. After the sink points
 * {@link #entries} at each tuple's state, {@link #update} applies every non-{@code DISTINCT}
 * aggregate in one of four shapes chosen once per batch from the flatness of the key chunk and the
 * argument's chunk, weighing each tuple by the result set's multiplicity times the selected counts
 * of the aggregate's multiplicity chunks; nothing is flattened or copied. {@link #insertDistinct}
 * stores each {@code DISTINCT} aggregate's (group keys, argument) tuples, multiplicity ignored, in
 * that aggregate's table, whose entry hash takes its partition bits from the group-key hash.
 *
 * <p>Lifetime: one worker of one sink ({@code WORKER_LOCAL}); scratch vectors live in the worker's
 * scope; heap arrays grow once per batch to the batch's tuple count, at most the vector capacity.
 */
final class AggregateWorker implements AutoCloseable {

  /** Hash bits 52-59: the partition field of every hash-table hash. */
  static final long PARTITION_FIELD = 0xFFL << HashTable.PARTITION_SHIFT;

  private static final VectorView[] NO_VIEWS = new VectorView[0];
  private static final int[] NO_POSITIONS = new int[0];

  private final int operatorId;
  private final WorkerContext worker;
  private final List<DataPos> keys;
  private final KeyShape[] keyShapes;
  // Worker-local nested key hashing, one per nested key; null for a scalar key.
  private final NestedValues[] nestedKeys;
  private final AggregateSpec[] aggregates;
  private final int[] inputScope;

  private final DataChunk[] keyChunks;
  private final DataChunk unflatKeyChunk;
  private final DataChunk[] unflatInputChunks;
  private final DataChunk[] chunks;
  final VectorView[] keyViews;
  final int[] keyFlat;
  private final int capacity;
  int[] tuples = HeapScratch.emptyInts();
  final AggregateEntries entries;

  private final DataChunk[] argumentChunks;
  private final boolean[] argumentFlat;
  private final KeyShape[] argumentShapes;
  private final NestedValues[] nestedArguments;
  private final DataChunk[][] multiplicityChunks;
  private int[] argumentPositions = HeapScratch.emptyInts();
  // The per-aggregate arguments of a generated update; reused every batch.
  private final VectorView[] stageArguments;
  private final int[][] stagePositions;
  private final long[] stageMultiplicities;
  private final boolean[] stagePerTuple;
  private final int[] stageSelected;
  private final int[][] flatPositions;
  // Verification mode's state snapshots: before, after the generated update, after the
  // interpreted one; grown when a batch needs more.
  private byte[] verifyBefore = new byte[0];
  private byte[] verifyGenerated = new byte[0];
  private byte[] verifyInterpreted = new byte[0];
  // The fused update of the region feeding the sink, or null.
  private final FusedUpdate fused;

  private final DataChunk scratch;
  private final ValueVector groupHashes;
  private final ValueVector distinctHashes;
  private final ValueVector argumentHashes;

  private final HashTable[] distinctTables;
  private final HashTable.WorkerPartitions[] distinctPartitions;
  private final VectorView[] distinctKeyViews;
  private final int[] distinctKeyFlat;
  private int[] distinctTuples = HeapScratch.emptyInts();
  private long[] distinctHandles = HeapScratch.emptyLongs();
  private final VectorView[] groupHashPayload = new VectorView[1];
  // One-key arguments of a generated DISTINCT argument hash; reused every batch.
  private final VectorView[] argumentKeys = new VectorView[1];
  private final int[] argumentFlatRow = new int[1];
  private final int[] argumentTuple = new int[1];
  private final int[] groupHashFlat = new int[1];

  /**
   * @param keys the key positions; empty for the simple aggregate
   * @param keyShapes the admitted shape of each key, as its hash table admitted it
   * @param inputScope the chunk positions of the sink input's groups in scope
   * @param distinctTables each {@code DISTINCT} aggregate's table, {@code null} for the others
   */
  AggregateWorker(
      int operatorId,
      WorkerContext worker,
      ResultSetDescriptor descriptor,
      List<DataPos> keys,
      KeyShape[] keyShapes,
      AggregateSpec[] aggregates,
      int[] inputScope,
      HashTable[] distinctTables) {
    this.operatorId = operatorId;
    this.worker = worker;
    this.fused = worker.fusedUpdate();
    this.keys = keys;
    this.keyShapes = keyShapes.clone();
    this.nestedKeys = nestedValues(this.keyShapes, worker.governor());
    this.aggregates = aggregates;
    this.inputScope = inputScope;
    this.chunks = worker.chunks().toArray(DataChunk[]::new);
    this.keyChunks = new DataChunk[keys.size()];
    DataChunk unflat = null;
    for (int k = 0; k < keyChunks.length; k++) {
      keyChunks[k] = worker.chunk(keys.get(k).chunkPosition());
      if (!flat(descriptor, keys.get(k).chunkPosition())) {
        if (unflat != null && unflat != keyChunks[k]) {
          throw new IllegalStateException("aggregate " + operatorId + " has two unflat key groups");
        }
        unflat = keyChunks[k];
      }
    }
    this.unflatKeyChunk = unflat;
    int unflatCount = 0;
    for (int position : inputScope) {
      unflatCount += flat(descriptor, position) ? 0 : 1;
    }
    this.unflatInputChunks = new DataChunk[unflatCount];
    int u = 0;
    for (int position : inputScope) {
      if (!flat(descriptor, position)) {
        unflatInputChunks[u++] = worker.chunk(position);
      }
    }
    int capacity = 1;
    for (DataChunk chunk : chunks) {
      capacity = Math.max(capacity, chunk.capacity());
    }
    this.keyViews = new VectorView[keys.size()];
    this.keyFlat = new int[keys.size()];
    this.capacity = capacity;
    this.entries = AggregateEntries.growable(capacity);
    this.argumentChunks = new DataChunk[aggregates.length];
    this.argumentFlat = new boolean[aggregates.length];
    this.argumentShapes = new KeyShape[aggregates.length];
    this.stageArguments = new VectorView[aggregates.length];
    this.stagePositions = new int[aggregates.length][];
    this.stageMultiplicities = new long[aggregates.length];
    this.stagePerTuple = new boolean[aggregates.length];
    this.stageSelected = new int[aggregates.length];
    this.flatPositions = new int[aggregates.length][];
    for (int a = 0; a < aggregates.length; a++) {
      flatPositions[a] = HeapScratch.emptyInts();
    }
    this.multiplicityChunks = new DataChunk[aggregates.length][];
    for (int a = 0; a < aggregates.length; a++) {
      AggregateSpec aggregate = aggregates[a];
      if (aggregate.argument() != null) {
        int position = aggregate.argument().chunkPosition();
        argumentChunks[a] = worker.chunk(position);
        argumentFlat[a] = flat(descriptor, position);
        if (distinctTables[a] != null) {
          // The DISTINCT table admitted the argument as its last key.
          argumentShapes[a] = distinctTables[a].keyShape(keys.size());
        }
        if (aggregate.distinct()
            && unflatKeyChunk != null
            && !argumentFlat[a]
            && argumentChunks[a] != unflatKeyChunk) {
          throw new IllegalStateException(
              "aggregate "
                  + operatorId
                  + ": DISTINCT argument "
                  + aggregate.name()
                  + " is unflat outside the unflat key group");
        }
      }
      int[] positions = aggregate.multiplicityChunks();
      multiplicityChunks[a] = new DataChunk[positions.length];
      for (int m = 0; m < positions.length; m++) {
        multiplicityChunks[a][m] = worker.chunk(positions[m]);
      }
    }
    this.nestedArguments = nestedValues(argumentShapes, worker.governor());
    this.distinctTables = distinctTables;
    this.distinctPartitions = new HashTable.WorkerPartitions[aggregates.length];
    this.distinctKeyViews = new VectorView[keys.size() + 1];
    this.distinctKeyFlat = new int[keys.size() + 1];
    DataChunk scratchChunk = DataChunk.create(capacity, worker.governor(), worker.scope());
    try {
      this.groupHashes = hashVector(scratchChunk, 0, capacity);
      this.distinctHashes = hashVector(scratchChunk, 1, capacity);
      this.argumentHashes = hashVector(scratchChunk, 2, capacity);
      int slots = worker.execution().options().aggregateDirectorySlots();
      for (int a = 0; a < aggregates.length; a++) {
        if (distinctTables[a] != null) {
          distinctPartitions[a] =
              distinctTables[a].openPartitions(
                  worker.governor(), worker.workerIndex(), worker.pipeline().id(), capacity);
          distinctPartitions[a].openDirectory(slots);
        }
      }
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = closeDistinct(null);
      cleanup = Cleanup.close(scratchChunk, cleanup);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
    this.scratch = scratchChunk;
  }

  /** Nested operations for each nested shape of {@code shapes}; null for scalar or absent ones. */
  private static NestedValues[] nestedValues(KeyShape[] shapes, MemoryGovernor governor) {
    NestedValues[] nested = new NestedValues[shapes.length];
    for (int i = 0; i < shapes.length; i++) {
      if (shapes[i] != null && shapes[i].nested()) {
        nested[i] = new NestedValues(shapes[i], governor);
      }
    }
    return nested;
  }

  /** The most tuples one batch holds. */
  int capacity() {
    return capacity;
  }

  /** A non-nullable {@code int64} hash vector in slot {@code slot} of the scratch chunk. */
  private ValueVector hashVector(DataChunk chunk, int slot, int capacity) {
    ValueVector vector =
        ValueVector.allocate(
            VectorLayout.fixedWidth(8, false),
            capacity,
            chunk.state(),
            worker.governor(),
            worker.scope());
    try {
      chunk.setVector(slot, vector);
    } catch (RuntimeException | Error failure) {
      vector.close();
      throw failure;
    }
    vector.setBaseAndCount(0, capacity);
    return vector;
  }

  private static boolean flat(ResultSetDescriptor descriptor, int chunkPosition) {
    ResultSetDescriptor.ChunkDescriptor chunk = descriptor.chunks().get(chunkPosition);
    return chunk.flat() || chunk.singleState();
  }

  private static int flatPosition(DataChunk chunk) {
    return chunk.state().selection().lastPosition();
  }

  /**
   * The factorized tuples of the current batch, multiplicity included, for the profile: saturated
   * at {@code Long.MAX_VALUE}, so a counter never fails a query whose aggregates are in range.
   */
  long tupleCount() {
    long product = worker.resultSet().multiplicity();
    for (int position : inputScope) {
      long selected = chunks[position].state().selection().selectedCount();
      long next = product * selected;
      if (Math.multiplyHigh(product, selected) != 0 || next < 0) {
        return Long.MAX_VALUE;
      }
      product = next;
    }
    return product;
  }

  /**
   * Reads the batch's keys, tuples, and group hashes, hashed by {@code stage} when one is bound;
   * returns the tuple count, or 0 when an unflat input chunk selects nothing and the batch holds no
   * tuple.
   */
  int prepare(KeyHashStage stage) {
    int count = prepareTuples();
    if (count > 0) {
      hashPrepared(stage, count);
    }
    return count;
  }

  /**
   * {@link #prepare} without hashing: reads the batch's keys and tuples; returns the tuple count,
   * or 0 when an unflat input chunk selects nothing. {@link #hashPrepared} hashes them later.
   */
  int prepareTuples() {
    for (DataChunk chunk : unflatInputChunks) {
      if (chunk.state().selection().selectedCount() == 0) {
        return 0;
      }
    }
    for (int k = 0; k < keyViews.length; k++) {
      keyViews[k] = keyChunks[k].vector(keys.get(k).vectorPosition()).view();
      keyFlat[k] = keyChunks[k] == unflatKeyChunk ? -1 : flatPosition(keyChunks[k]);
    }
    int count;
    if (unflatKeyChunk == null) {
      tuples = HeapScratch.ensure(tuples, 1, capacity);
      entries.ensure(1);
      tuples[0] = 0;
      count = 1;
    } else {
      SelectionVector selection = unflatKeyChunk.state().selection();
      int selected = (int) selection.selectedCount();
      tuples = HeapScratch.ensure(tuples, selected, capacity);
      entries.ensure(selected);
      count = SelectionCursor.fillPositions(selection, tuples);
    }
    return count;
  }

  /**
   * Hashes the {@code count} tuples {@link #prepareTuples} read, through {@code stage} if bound.
   */
  void hashPrepared(KeyHashStage stage, int count) {
    if (keyViews.length > 0) {
      if (stage != null) {
        stage.hashKeys(keyViews, keyFlat, tuples, count, groupHashes.view());
      } else {
        hashKeys(count);
      }
    }
  }

  /** The group hashes, at each tuple's position. */
  VectorView groupHashes() {
    return groupHashes.view();
  }

  /**
   * Writes the combined hash of tuple {@code t}'s keys at row {@code tuples[t]} of the group
   * hashes, keys combined left to right: an unflat key through the vector kernel over its
   * selection, a flat key once; nested keys through their worker-local {@link NestedValues}.
   */
  private void hashKeys(int count) {
    VectorView hashView = groupHashes.view();
    for (int k = 0; k < keyViews.length; k++) {
      if (keyFlat[k] < 0) {
        ValueVector key = unflatKeyChunk.vector(keys.get(k).vectorPosition());
        SelectionVector selection = unflatKeyChunk.state().selection();
        if (k == 0) {
          VectorHashFunctions.computeHash(keyShapes[k], nestedKeys[k], key, selection, hashView);
        } else {
          VectorHashFunctions.combineHash(keyShapes[k], nestedKeys[k], key, selection, hashView);
        }
        continue;
      }
      long keyHash =
          VectorHashFunctions.hashAt(keyShapes[k], nestedKeys[k], keyViews[k], keyFlat[k]);
      for (int t = 0; t < count; t++) {
        int tuple = tuples[t];
        hashView.setLong(
            tuple, k == 0 ? keyHash : HashDefinitions.combine(hashView.getLong(tuple), keyHash));
      }
    }
  }

  /**
   * Applies every non-{@code DISTINCT} aggregate to the {@code count} tuples whose state {@link
   * #entries} points at.
   *
   * @throws AggregateOverflowException when a count or a sum leaves its range
   */
  void update(int count) {
    update(count, null);
  }

  /**
   * {@link #update(int)}, through the fused update of the region feeding the sink while it is
   * active (the region then wrote no fused argument column), else through {@code stage}'s generated
   * update when it has one: an argument in the unflat key group or flat is read per tuple; a
   * factorized argument outside the key group is reduced over its whole selection for every tuple,
   * as {@code updateAll} does.
   */
  void update(int count, AggregateStage stage) {
    if (fused == null) {
      unfusedUpdate(count, stage);
      return;
    }
    if (fused.active()) {
      stageArguments(count);
      fused.update(
          entries,
          count,
          stageArguments,
          stagePositions,
          stagePerTuple,
          stageSelected,
          stageMultiplicities);
      return;
    }
    // The region's path choice sees this update too, as the fused path's update includes the
    // arguments' evaluation.
    long start = fused.unfusedStart();
    unfusedUpdate(count, stage);
    fused.unfusedEnd(start);
  }

  private void unfusedUpdate(int count, AggregateStage stage) {
    if (stage != null) {
      stageArguments(count);
      if (stage.verifies()) {
        verifiedUpdate(count, stage);
        return;
      }
      if (generatedUpdate(count, stage)) {
        return;
      }
    }
    interpretedUpdate(count);
  }

  private boolean generatedUpdate(int count, AggregateStage stage) {
    return stage.update(
        entries,
        count,
        stageArguments,
        stagePositions,
        stagePerTuple,
        stageSelected,
        stageMultiplicities);
  }

  /**
   * Verification mode: the generated update from the batch's state, then, from the same state
   * restored, the interpreted update, whose result the sink keeps; the two must leave the same
   * state bytes for every entry and fail with the same overflow.
   */
  private void verifiedUpdate(int count, AggregateStage stage) {
    verifyBefore = saveState(count, verifyBefore);
    AggregateOverflowException generatedFailure = null;
    boolean generated;
    try {
      generated = generatedUpdate(count, stage);
    } catch (AggregateOverflowException failure) {
      generatedFailure = failure;
      generated = true;
    }
    if (!generated) {
      interpretedUpdate(count);
      return;
    }
    verifyGenerated = saveState(count, verifyGenerated);
    restoreState(count, verifyBefore);
    AggregateOverflowException interpretedFailure = null;
    try {
      interpretedUpdate(count);
    } catch (AggregateOverflowException failure) {
      interpretedFailure = failure;
    }
    if (generatedFailure != null || interpretedFailure != null) {
      if (generatedFailure == null
          || interpretedFailure == null
          || !generatedFailure.getMessage().equals(interpretedFailure.getMessage())) {
        throw stage.verificationFailure(
            "the generated update "
                + (generatedFailure == null ? "did not fail" : "failed: " + generatedFailure)
                + ", the interpreted update "
                + (interpretedFailure == null ? "did not fail" : "failed: " + interpretedFailure));
      }
      throw interpretedFailure;
    }
    verifyInterpreted = saveState(count, verifyInterpreted);
    int bytes = stateSnapshotBytes(count);
    int mismatch =
        java.util.Arrays.mismatch(verifyGenerated, 0, bytes, verifyInterpreted, 0, bytes);
    if (mismatch >= 0) {
      throw stage.verificationFailure(
          "entry state differs at byte " + mismatch + " of the batch's " + count + " entries");
    }
  }

  /** The bytes {@link #saveState} copies for {@code count} entries. */
  private int stateSnapshotBytes(int count) {
    int perEntry = 0;
    for (AggregateSpec aggregate : aggregates) {
      if (aggregate.distinct()) {
        continue;
      }
      AggregateFunction function = aggregate.function();
      perEntry += function.columnWidth(0);
      if (twoColumns(function)) {
        perEntry += function.columnWidth(1);
      }
    }
    return Math.multiplyExact(perEntry, count);
  }

  private static boolean twoColumns(AggregateFunction function) {
    return switch (function.kind()) {
      case COUNT_STAR, COUNT -> false;
      case SUM, AVG, MIN, MAX, PLUGIN, COLLECT -> true;
    };
  }

  /**
   * Copies, entry by entry, every non-{@code DISTINCT} aggregate's state of the batch's entries
   * into {@code into} (grown when short): each value column's bytes, and a seen bitmap's byte.
   */
  private byte[] saveState(int count, byte[] into) {
    int bytes = stateSnapshotBytes(count);
    byte[] out = into.length >= bytes ? into : new byte[bytes];
    int at = 0;
    for (int t = 0; t < count; t++) {
      for (AggregateSpec aggregate : aggregates) {
        if (!aggregate.distinct()) {
          at = stateColumns(aggregate.function(), t, out, at, true);
        }
      }
    }
    return out;
  }

  /** Writes the bytes {@link #saveState} saved back, last entry first, so repeats end restored. */
  private void restoreState(int count, byte[] from) {
    int end = stateSnapshotBytes(count);
    for (int t = count - 1; t >= 0; t--) {
      for (int a = aggregates.length - 1; a >= 0; a--) {
        if (aggregates[a].distinct()) {
          continue;
        }
        AggregateFunction function = aggregates[a].function();
        int width = function.columnWidth(0) + (twoColumns(function) ? function.columnWidth(1) : 0);
        end -= width;
        stateColumns(function, t, from, end, false);
      }
    }
  }

  /**
   * Copies {@code function}'s state of entry {@code t} to ({@code save}) or from {@code bytes} at
   * {@code at}; returns the offset after it.
   */
  private int stateColumns(AggregateFunction function, int t, byte[] bytes, int at, boolean save) {
    int slot = entries.slots()[t];
    MemorySegment region = entries.regions()[slot];
    long base = entries.bases()[slot];
    long capacity = entries.capacities()[slot];
    long row = entries.rows()[t];
    for (int column = 0; column < (twoColumns(function) ? 2 : 1); column++) {
      int width = function.columnWidth(column);
      long start = base + function.columnStart(capacity, column);
      boolean bitmap =
          column == 1
              && function.kind() != AggregateKind.AVG
              && function.kind() != AggregateKind.COLLECT;
      long state = bitmap ? start + (row >>> 3) : start + row * width;
      if (save) {
        MemorySegment.copy(region, ValueLayout.JAVA_BYTE, state, bytes, at, width);
      } else {
        MemorySegment.copy(bytes, at, region, ValueLayout.JAVA_BYTE, state, width);
      }
      at += width;
    }
    return at;
  }

  /** The interpreted updates of every non-{@code DISTINCT} aggregate. */
  private void interpretedUpdate(int count) {
    for (int a = 0; a < aggregates.length; a++) {
      AggregateSpec aggregate = aggregates[a];
      if (aggregate.distinct()) {
        continue;
      }
      AggregateFunction function = aggregate.function();
      long multiplicity = multiplicity(a);
      if (aggregate.argument() == null) {
        function.updateEach(entries, count, null, NO_POSITIONS, multiplicity);
        continue;
      }
      DataChunk chunk = argumentChunks[a];
      int slot = aggregate.argument().vectorPosition();
      if (chunk == unflatKeyChunk) {
        function.updateEach(entries, count, chunk.vector(slot).view(), tuples, multiplicity);
      } else if (argumentFlat[a]) {
        int position = flatPosition(chunk);
        argumentPositions = HeapScratch.ensure(argumentPositions, count, capacity);
        for (int t = 0; t < count; t++) {
          argumentPositions[t] = position;
        }
        function.updateEach(
            entries, count, chunk.vector(slot).view(), argumentPositions, multiplicity);
      } else {
        SelectionVector selection = chunk.state().selection();
        argumentPositions =
            HeapScratch.ensure(argumentPositions, (int) selection.selectedCount(), capacity);
        int selected = SelectionCursor.fillPositions(selection, argumentPositions);
        ValueVector argument = chunk.vector(slot);
        for (int t = 0; t < count; t++) {
          function.updateAll(
              entries, t, argument, selection, argumentPositions, selected, multiplicity);
        }
      }
    }
  }

  /** Fills the per-aggregate arguments of a generated update for the prepared batch. */
  private void stageArguments(int count) {
    for (int a = 0; a < aggregates.length; a++) {
      AggregateSpec aggregate = aggregates[a];
      stageArguments[a] = null;
      stagePositions[a] = NO_POSITIONS;
      stageMultiplicities[a] = 0;
      stagePerTuple[a] = false;
      stageSelected[a] = count;
      if (aggregate.distinct()) {
        continue;
      }
      stageMultiplicities[a] = multiplicity(a);
      if (aggregate.argument() == null) {
        continue;
      }
      DataChunk chunk = argumentChunks[a];
      stageArguments[a] = chunk.vector(aggregate.argument().vectorPosition()).view();
      if (chunk == unflatKeyChunk) {
        stagePositions[a] = tuples;
      } else if (!argumentFlat[a]) {
        SelectionVector selection = chunk.state().selection();
        flatPositions[a] =
            HeapScratch.ensure(flatPositions[a], (int) selection.selectedCount(), capacity);
        stageSelected[a] = SelectionCursor.fillPositions(selection, flatPositions[a]);
        stagePositions[a] = flatPositions[a];
        stagePerTuple[a] = true;
      } else {
        int position = flatPosition(chunk);
        flatPositions[a] = HeapScratch.ensure(flatPositions[a], count, capacity);
        java.util.Arrays.fill(flatPositions[a], 0, count, position);
        stagePositions[a] = flatPositions[a];
      }
    }
  }

  /** The result set's multiplicity times the selected counts of aggregate {@code a}'s chunks. */
  private long multiplicity(int a) {
    long multiplicity = worker.resultSet().multiplicity();
    for (DataChunk chunk : multiplicityChunks[a]) {
      long selected = chunk.state().selection().selectedCount();
      long product = multiplicity * selected;
      if (Math.multiplyHigh(multiplicity, selected) != 0 || product < 0) {
        throw new AggregateOverflowException(
            "multiplicity overflow: " + multiplicity + " times " + selected);
      }
      multiplicity = product;
    }
    return multiplicity;
  }

  /**
   * Stores the (group keys, argument) tuples of every {@code DISTINCT} aggregate of the prepared
   * batch in its table, null arguments included; {@code count} is {@link #prepare}'s result.
   */
  void insertDistinct(int count, AggregateStage stage) {
    for (int a = 0; a < aggregates.length; a++) {
      if (distinctPartitions[a] == null) {
        continue;
      }
      KeyHashStage argumentStage = stage == null ? null : stage.distinctArgument(a);
      DataChunk argumentChunk = argumentChunks[a];
      ValueVector argumentVector = argumentChunk.vector(aggregates[a].argument().vectorPosition());
      VectorView argument = argumentVector.view();
      int argumentFlatPosition = argumentFlat[a] ? flatPosition(argumentChunk) : -1;
      int[] driving;
      int n;
      SelectionVector drivingSelection;
      if (unflatKeyChunk != null) {
        driving = tuples;
        n = count;
        drivingSelection = unflatKeyChunk.state().selection();
      } else if (argumentFlatPosition < 0) {
        drivingSelection = argumentChunk.state().selection();
        distinctTuples =
            HeapScratch.ensure(distinctTuples, (int) drivingSelection.selectedCount(), capacity);
        driving = distinctTuples;
        n = SelectionCursor.fillPositions(drivingSelection, distinctTuples);
      } else {
        driving = tuples;
        n = 1;
        drivingSelection = null;
      }
      distinctHandles = HeapScratch.ensure(distinctHandles, n, capacity);
      int keyCount = keyViews.length;
      System.arraycopy(keyViews, 0, distinctKeyViews, 0, keyCount);
      System.arraycopy(keyFlat, 0, distinctKeyFlat, 0, keyCount);
      distinctKeyViews[keyCount] = argument;
      distinctKeyFlat[keyCount] = argumentFlatPosition;
      long constantArgumentHash = 0;
      VectorView argumentHashView = argumentHashes.view();
      if (argumentStage != null) {
        // The generated hash writes at the driving rows, or once at the flat row.
        argumentKeys[0] = argument;
        argumentFlatRow[0] = argumentFlatPosition;
        if (argumentFlatPosition >= 0) {
          argumentTuple[0] = argumentFlatPosition;
          argumentStage.hashKeys(argumentKeys, argumentFlatRow, argumentTuple, 1, argumentHashView);
          constantArgumentHash = argumentHashView.getLong(argumentFlatPosition);
        } else {
          argumentStage.hashKeys(argumentKeys, argumentFlatRow, driving, n, argumentHashView);
        }
      } else if (argumentFlatPosition >= 0) {
        constantArgumentHash =
            VectorHashFunctions.hashAt(
                argumentShapes[a], nestedArguments[a], argument, argumentFlatPosition);
      } else {
        VectorHashFunctions.computeHash(
            argumentShapes[a],
            nestedArguments[a],
            argumentVector,
            drivingSelection,
            argumentHashView);
      }
      VectorView groupHashView = groupHashes.view();
      VectorView hashView = distinctHashes.view();
      for (int i = 0; i < n; i++) {
        int position = driving[i];
        long argumentHash =
            argumentFlatPosition >= 0 ? constantArgumentHash : argumentHashView.getLong(position);
        long hash;
        if (keyCount == 0) {
          hash = argumentHash;
        } else {
          long group = groupHashView.getLong(unflatKeyChunk != null ? position : 0);
          hash =
              (HashDefinitions.combine(group, argumentHash) & ~PARTITION_FIELD)
                  | (group & PARTITION_FIELD);
        }
        hashView.setLong(position, hash);
      }
      VectorView[] payloads = NO_VIEWS;
      int[] payloadFlat = NO_POSITIONS;
      if (keyCount > 0) {
        groupHashPayload[0] = groupHashView;
        groupHashFlat[0] = unflatKeyChunk != null ? -1 : 0;
        payloads = groupHashPayload;
        payloadFlat = groupHashFlat;
      }
      distinctPartitions[a].findOrAppend(
          distinctKeyViews,
          distinctKeyFlat,
          hashView,
          payloads,
          payloadFlat,
          driving,
          n,
          distinctHandles);
    }
  }

  /** The worker's partitions of aggregate {@code a}'s {@code DISTINCT} table, or {@code null}. */
  HashTable.WorkerPartitions distinctPartitions(int a) {
    return distinctPartitions[a];
  }

  /**
   * Closes the {@code DISTINCT} directories, adds their entries and resets to the profile, and
   * hands the partitions to their tables; once, at the sink's combine.
   */
  void publishDistinct() {
    for (int a = 0; a < aggregates.length; a++) {
      HashTable.WorkerPartitions partitions = distinctPartitions[a];
      if (partitions == null) {
        continue;
      }
      partitions.closeDirectory();
      worker
          .profile()
          .add(
              QueryProfile.Metric.AGGREGATE_DISTINCT_ENTRIES,
              operatorId,
              partitions.appendedEntries());
      distinctTables[a].publish(worker.workerIndex(), partitions);
      distinctPartitions[a] = null;
    }
  }

  private RuntimeException closeDistinct(RuntimeException failure) {
    for (int a = 0; a < distinctPartitions.length; a++) {
      if (distinctPartitions[a] != null) {
        failure = Cleanup.close(distinctPartitions[a], failure);
        distinctPartitions[a] = null;
      }
    }
    return failure;
  }

  @Override
  public void close() {
    RuntimeException failure = closeDistinct(null);
    failure = HashTable.closeNestedKeys(nestedKeys, failure);
    failure = HashTable.closeNestedKeys(nestedArguments, failure);
    entries.clear();
    failure = Cleanup.close(scratch, failure);
    if (failure != null) {
      throw failure;
    }
  }
}
