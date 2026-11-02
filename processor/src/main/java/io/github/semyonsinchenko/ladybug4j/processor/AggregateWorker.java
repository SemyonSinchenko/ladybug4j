package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException;
import io.github.semyonsinchenko.ladybug4j.function.hash.KeyHash;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import java.util.List;

/**
 * The per-worker input side shared by the hash-aggregate and simple-aggregate sinks: native {@code
 * HashAggregate::executeInternal} and {@code SimpleAggregate::executeInternal} with {@code
 * updateAggState} (change 43 design D6).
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
  private final PhysicalTypeId[] keyTypes;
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
  private final PhysicalTypeId[] argumentTypes;
  private final DataChunk[][] multiplicityChunks;
  private int[] argumentPositions = HeapScratch.emptyInts();
  private final SelectionCursor cursor = new SelectionCursor();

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
  private final int[] groupHashFlat = new int[1];

  /**
   * @param keys the key positions; empty for the simple aggregate
   * @param inputScope the chunk positions of the sink input's groups in scope
   * @param distinctTables each {@code DISTINCT} aggregate's table, {@code null} for the others
   */
  AggregateWorker(
      int operatorId,
      WorkerContext worker,
      ResultSetDescriptor descriptor,
      List<DataPos> keys,
      PhysicalTypeId[] keyTypes,
      AggregateSpec[] aggregates,
      int[] inputScope,
      HashTable[] distinctTables) {
    this.operatorId = operatorId;
    this.worker = worker;
    this.keys = keys;
    this.keyTypes = keyTypes;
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
    this.argumentTypes = new PhysicalTypeId[aggregates.length];
    this.multiplicityChunks = new DataChunk[aggregates.length][];
    for (int a = 0; a < aggregates.length; a++) {
      AggregateSpec aggregate = aggregates[a];
      if (aggregate.argument() != null) {
        int position = aggregate.argument().chunkPosition();
        argumentChunks[a] = worker.chunk(position);
        argumentFlat[a] = flat(descriptor, position);
        argumentTypes[a] = aggregate.argumentType().physicalType();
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
   * Reads the batch's keys, tuples, and group hashes; returns the tuple count, or 0 when an unflat
   * input chunk selects nothing and the batch holds no tuple.
   */
  int prepare() {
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
      count = 0;
      SelectionVector selection = unflatKeyChunk.state().selection();
      int selected = (int) selection.selectedCount();
      tuples = HeapScratch.ensure(tuples, selected, capacity);
      entries.ensure(selected);
      cursor.reset(selection);
      for (int position = cursor.next(); position >= 0; position = cursor.next()) {
        tuples[count++] = position;
      }
    }
    if (keyViews.length > 0) {
      hashKeys(count);
    }
    return count;
  }

  /** The group hashes, at each tuple's position. */
  VectorView groupHashes() {
    return groupHashes.view();
  }

  /**
   * Writes the combined hash of tuple {@code t}'s keys at row {@code tuples[t]} of the group
   * hashes, keys combined left to right: an unflat key through the vector kernel over its
   * selection, a flat key once through {@link KeyHash}.
   */
  private void hashKeys(int count) {
    VectorView hashView = groupHashes.view();
    for (int k = 0; k < keyViews.length; k++) {
      if (keyFlat[k] < 0) {
        ValueVector key = unflatKeyChunk.vector(keys.get(k).vectorPosition());
        SelectionVector selection = unflatKeyChunk.state().selection();
        if (k == 0) {
          VectorHashFunctions.computeHash(keyTypes[k], key, selection, hashView);
        } else {
          VectorHashFunctions.combineHash(keyTypes[k], key, selection, hashView);
        }
        continue;
      }
      long keyHash = scalarHash(keyTypes[k], keyViews[k], keyFlat[k]);
      for (int t = 0; t < count; t++) {
        int tuple = tuples[t];
        hashView.setLong(
            tuple, k == 0 ? keyHash : KeyHash.combine(hashView.getLong(tuple), keyHash));
      }
    }
  }

  /**
   * The native hash of {@code view}'s value at {@code position}; a null hashes to native's null.
   */
  static long scalarHash(PhysicalTypeId type, VectorView view, int position) {
    if (view.mayHaveNulls() && !view.isValid(position)) {
      return KeyHash.NULL;
    }
    return switch (type) {
      case BOOL -> KeyHash.ofBool(view.getBoolean(position));
      case INT8 -> KeyHash.ofSigned(view.getByte(position));
      case INT16 -> KeyHash.ofSigned(view.getShort(position));
      case INT32 -> KeyHash.ofSigned(view.getInt(position));
      case INT64 -> KeyHash.ofSigned(view.getLong(position));
      case UINT8 -> KeyHash.ofUnsigned(view.getByte(position) & 0xFFL);
      case UINT16 -> KeyHash.ofUnsigned(view.getShort(position) & 0xFFFFL);
      case UINT32 -> KeyHash.ofUnsigned(view.getInt(position) & 0xFFFF_FFFFL);
      case UINT64 -> KeyHash.ofUnsigned(view.getLong(position));
      case FLOAT -> KeyHash.ofFloat(view.getFloat(position));
      case DOUBLE -> KeyHash.ofDouble(view.getDouble(position));
      case STRING -> {
        long start = view.utf8Start(position);
        yield KeyHash.ofString(view.data(), start, (int) (view.utf8End(position) - start));
      }
      case INTERNAL_ID -> KeyHash.ofInternalId(view.tableIdAt(position), view.offsetAt(position));
      case ANY,
          INT128,
          INTERVAL,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalStateException("no aggregate key hash for " + type);
    };
  }

  /**
   * Applies every non-{@code DISTINCT} aggregate to the {@code count} tuples whose state {@link
   * #entries} points at.
   *
   * @throws AggregateOverflowException when a count or a sum leaves its range
   */
  void update(int count) {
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
        int selected = 0;
        cursor.reset(selection);
        for (int position = cursor.next(); position >= 0; position = cursor.next()) {
          argumentPositions[selected++] = position;
        }
        ValueVector argument = chunk.vector(slot);
        for (int t = 0; t < count; t++) {
          function.updateAll(
              entries, t, argument, selection, argumentPositions, selected, multiplicity);
        }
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
  void insertDistinct(int count) {
    for (int a = 0; a < aggregates.length; a++) {
      if (distinctPartitions[a] == null) {
        continue;
      }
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
        n = 0;
        drivingSelection = argumentChunk.state().selection();
        distinctTuples =
            HeapScratch.ensure(distinctTuples, (int) drivingSelection.selectedCount(), capacity);
        driving = distinctTuples;
        cursor.reset(drivingSelection);
        for (int position = cursor.next(); position >= 0; position = cursor.next()) {
          distinctTuples[n++] = position;
        }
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
      if (argumentFlatPosition >= 0) {
        constantArgumentHash = scalarHash(argumentTypes[a], argument, argumentFlatPosition);
      } else {
        VectorHashFunctions.computeHash(
            argumentTypes[a], argumentVector, drivingSelection, argumentHashView);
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
              (KeyHash.combine(group, argumentHash) & ~PARTITION_FIELD) | (group & PARTITION_FIELD);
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
    entries.clear();
    failure = Cleanup.close(scratch, failure);
    if (failure != null) {
      throw failure;
    }
  }
}
