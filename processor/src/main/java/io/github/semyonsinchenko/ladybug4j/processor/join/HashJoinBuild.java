package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStageTap;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSetDescriptor;
import io.github.semyonsinchenko.ladybug4j.processor.Sink;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.KeyHashStage;
import io.github.semyonsinchenko.ladybug4j.processor.sort.IdListSort;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The hash-join build sink: native {@code HashJoinBuild} ({@code
 * src/processor/operator/hash_join/hash_join_build.cpp}). Each worker appends its batches into its
 * own {@link HashTable.WorkerPartitions}: one build tuple per selected position of the unflat key
 * group (one when every key is flat), {@code multiplicity} times; the table skips null keys ({@link
 * KeyEquality#SKIP}). Unflat key columns are hashed per batch through {@link VectorHashFunctions}
 * into a reused scratch vector; a flat key, one value per batch, is hashed once through {@link
 * HashDefinitions} and combined into every tuple. Flat payloads are stored per tuple; each list
 * payload group, an unflat non-key build group, is stored once per batch in every receiving
 * partition and referenced by its tuples. {@code combine} hands the partitions to the table; the
 * table's {@code finalize} builds the probe structure once.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the join table is the execution's
 * shared state of this operator, partitions are worker-local until combined.
 */
public final class HashJoinBuild implements PhysicalOperator {

  private final int id;
  private final int probeId;
  private final PhysicalOperator child;
  private final List<String> keyNames;
  private final List<DataPos> keys;
  private final List<String> payloadNames;
  private final List<DataPos> payloads;
  private final List<VectorLayout> payloadLayouts;
  private final List<List<DataPos>> lists;
  private final List<List<VectorLayout>> listLayouts;
  private final ResultSetDescriptor descriptor;
  private final boolean uniqueKeys;
  private final long rowLimit;
  // An intersect build; its first list group's column sortColumn, the intersect
  // node's ID, is sorted per batch (-1 when that ID is flat, a list of one).
  private final boolean intersect;
  private final int sortColumn;
  // Whether the table stores each tuple once with its multiplicity as a weight.
  private final boolean weighted;
  // The key types in key order; every one INTERNAL_ID unless a join is keyed on values.
  private final List<LogicalType> keyTypes;
  private final boolean idKeys;
  private final int hash;

  /**
   * @param probeId the ID of the {@link HashJoinProbe} that reads this build's table
   * @param keys the build keys' data positions; at most one lies in an unflat group
   * @param payloads the flat payload columns: in a flat group or in the unflat key group
   * @param lists the payload columns of each unflat non-key group, one list per group
   * @param uniqueKeys whether the probe emits first matches only and so needs unique build keys
   * @param rowLimit the most build rows; {@link HashTable#NO_ROW_LIMIT} outside tests
   */
  public HashJoinBuild(
      int id,
      int probeId,
      PhysicalOperator child,
      List<String> keyNames,
      List<DataPos> keys,
      List<String> payloadNames,
      List<DataPos> payloads,
      List<VectorLayout> payloadLayouts,
      List<List<DataPos>> lists,
      List<List<VectorLayout>> listLayouts,
      ResultSetDescriptor descriptor,
      boolean uniqueKeys,
      long rowLimit) {
    this(
        id,
        probeId,
        child,
        keyNames,
        keys,
        payloadNames,
        payloads,
        payloadLayouts,
        lists,
        listLayouts,
        descriptor,
        uniqueKeys,
        rowLimit,
        false,
        -1,
        false);
  }

  /**
   * An intersect build (native {@code IntersectBuild}) when {@code intersect}: each batch's
   * selected positions of the first list group are sorted by the internal IDs of that group's
   * column {@code sortColumn}, or {@code -1} when the intersect node's ID is a flat payload. With
   * {@code weighted} the table stores each tuple once with its batch multiplicity as its weight
   * ({@link HashTable#enableWeights}); only a flat-key hash-join probe reads such a table.
   */
  public HashJoinBuild(
      int id,
      int probeId,
      PhysicalOperator child,
      List<String> keyNames,
      List<DataPos> keys,
      List<String> payloadNames,
      List<DataPos> payloads,
      List<VectorLayout> payloadLayouts,
      List<List<DataPos>> lists,
      List<List<VectorLayout>> listLayouts,
      ResultSetDescriptor descriptor,
      boolean uniqueKeys,
      long rowLimit,
      boolean intersect,
      int sortColumn,
      boolean weighted) {
    this(
        id,
        probeId,
        child,
        keyNames,
        keys,
        payloadNames,
        payloads,
        payloadLayouts,
        lists,
        listLayouts,
        descriptor,
        uniqueKeys,
        rowLimit,
        intersect,
        sortColumn,
        weighted,
        Collections.nCopies(keys.size(), LogicalType.INTERNAL_ID));
  }

  /**
   * A build of the given key types: node internal IDs, or the values of a join keyed on property
   * values (a correlated optional leg or subquery). A key that is not an internal ID is a scalar
   * key type of the shared hash table, compared under {@link KeyEquality#JOIN}.
   */
  public HashJoinBuild(
      int id,
      int probeId,
      PhysicalOperator child,
      List<String> keyNames,
      List<DataPos> keys,
      List<String> payloadNames,
      List<DataPos> payloads,
      List<VectorLayout> payloadLayouts,
      List<List<DataPos>> lists,
      List<List<VectorLayout>> listLayouts,
      ResultSetDescriptor descriptor,
      boolean uniqueKeys,
      long rowLimit,
      boolean intersect,
      int sortColumn,
      boolean weighted,
      List<LogicalType> keyTypes) {
    if (keyTypes.size() != keys.size()) {
      throw new IllegalArgumentException(
          keyTypes.size() + " key types for " + keys.size() + " keys");
    }
    if (sortColumn >= 0 && (!intersect || lists.isEmpty())) {
      throw new IllegalArgumentException("only an intersect build sorts its first list group");
    }
    if (weighted && (intersect || uniqueKeys)) {
      throw new IllegalArgumentException("only a flat-key hash-join build stores weights");
    }
    this.id = id;
    this.probeId = probeId;
    this.child = child;
    this.keyNames = List.copyOf(keyNames);
    this.keys = List.copyOf(keys);
    this.payloadNames = List.copyOf(payloadNames);
    this.payloads = List.copyOf(payloads);
    this.payloadLayouts = List.copyOf(payloadLayouts);
    List<List<DataPos>> listCopies = new ArrayList<>();
    for (List<DataPos> list : lists) {
      listCopies.add(List.copyOf(list));
    }
    this.lists = List.copyOf(listCopies);
    List<List<VectorLayout>> layoutCopies = new ArrayList<>();
    for (List<VectorLayout> list : listLayouts) {
      layoutCopies.add(List.copyOf(list));
    }
    this.listLayouts = List.copyOf(layoutCopies);
    this.descriptor = descriptor;
    this.uniqueKeys = uniqueKeys;
    this.rowLimit = rowLimit;
    this.intersect = intersect;
    this.sortColumn = sortColumn;
    this.weighted = weighted;
    this.keyTypes = List.copyOf(keyTypes);
    boolean allIds = true;
    for (LogicalType type : this.keyTypes) {
      allIds &= type.equals(LogicalType.INTERNAL_ID);
    }
    this.idKeys = allIds;
    if (!idKeys && (intersect || weighted)) {
      throw new IllegalArgumentException("only a hash-join build keyed on node IDs is weighted");
    }
    this.hash = 31 * id + type().stableCode();
  }

  /** The number of join keys; for a generated key hash stage. */
  public int keyCount() {
    return keys.size();
  }

  /** The key types in key order, which the probe declares to the table. */
  public List<LogicalType> keyTypes() {
    return keyTypes;
  }

  /**
   * Whether every key is a node internal ID; only such a build gets a generated key hash stage and
   * the probe's ID fast paths.
   */
  public boolean idKeys() {
    return idKeys;
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return intersect ? PhysicalOperatorType.INTERSECT_BUILD : PhysicalOperatorType.HASH_JOIN_BUILD;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public boolean isSink() {
    return true;
  }

  /** The build pipeline's result-set descriptor: one chunk per group of the build schema. */
  ResultSetDescriptor descriptor() {
    return descriptor;
  }

  /** The column layouts of each list payload group, in group order. */
  List<List<VectorLayout>> listLayouts() {
    return listLayouts;
  }

  /** The flat payload column layouts, in stored column order. */
  List<VectorLayout> payloadLayouts() {
    return payloadLayouts;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    HashTable table =
        new HashTable(
            id,
            context,
            keyTypes,
            payloadLayouts,
            listLayouts,
            weighted ? Long.BYTES : 0,
            false,
            KeyEquality.JOIN,
            uniqueKeys,
            true,
            rowLimit);
    if (weighted) {
      table.enableWeights();
    }
    OperatorSpill spill = OperatorSpill.of(context, id, "join");
    if (spill != null) {
      table.enableJoinSpill(spill);
    }
    return table;
  }

  /** The build spills partition runs. */
  @Override
  public boolean spillable(ExecutionOptions options) {
    return true;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    return new LocalState(worker, input);
  }

  @Override
  public String describe() {
    List<String> listNames = new ArrayList<>();
    for (List<DataPos> list : lists) {
      listNames.add(PhysicalPlan.positions(list));
    }
    return "keys="
        + keyNames
        + " at "
        + PhysicalPlan.positions(keys)
        + " payloads="
        + payloadNames
        + " at "
        + PhysicalPlan.positions(payloads)
        + " lists="
        + listNames
        + (uniqueKeys ? " uniqueKeys" : "")
        + (weighted ? " weighted" : "")
        + (sortColumn >= 0 ? " sorted=" + sortColumn : "")
        + (intersect ? " intersect=#" : " probe=#")
        + probeId;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  private final class LocalState implements Sink {

    private final WorkerContext worker;
    private final OperatorLocalState input;
    private final OperatorProfile profile;
    private final HashTable table;
    private final DataChunk[] keyChunks;
    private final DataChunk[] payloadChunks;
    private final DataChunk[] listChunks;
    private final DataChunk unflatKeyChunk;
    private final VectorView[] keyViews;
    private final VectorView[] payloadViews;
    private final VectorView[][] listViews;
    private final int[] keyFlat;
    private final int[] payloadFlat;
    // Heap tuple and list scratch grows once per batch in append(), at most to its chunk capacity.
    private final int tupleCapacity;
    private int[] tuples = HeapScratch.emptyInts();
    private final int[][] listPositions;
    private final int[] listCounts;
    // Sort keys of an intersect build's list, grown once per batch like the list positions.
    private long[] sortTables = HeapScratch.emptyLongs();
    private long[] sortOffsets = HeapScratch.emptyLongs();
    private final SelectionCursor cursor = new SelectionCursor();
    private final DataChunk hashScratch;
    private final ValueVector hashes;
    // Per key, the nested hashing operations of a nested value key, else null.
    private final NestedValues[] nestedKeys;
    private final OperatorStageTap tap;
    private HashTable.WorkerPartitions partitions;
    // The worker's spillable consumer while the sink runs; null without spilling.
    private HashTableConsumer consumer;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      this.worker = worker;
      this.tap = new OperatorStageTap(worker, id);
      this.input = input;
      this.profile = worker.profile();
      this.table = (HashTable) worker.execution().sharedState(id);
      this.keyChunks = new DataChunk[keys.size()];
      DataChunk unflat = null;
      for (int k = 0; k < keyChunks.length; k++) {
        keyChunks[k] = worker.chunk(keys.get(k).chunkPosition());
        if (!flat(keys.get(k).chunkPosition())) {
          if (unflat != null && unflat != keyChunks[k]) {
            throw new IllegalStateException("hash join " + id + " has two unflat key groups");
          }
          unflat = keyChunks[k];
        }
      }
      this.unflatKeyChunk = unflat;
      this.payloadChunks = new DataChunk[payloads.size()];
      for (int c = 0; c < payloadChunks.length; c++) {
        payloadChunks[c] = worker.chunk(payloads.get(c).chunkPosition());
        if (payloadChunks[c] != unflatKeyChunk && !flat(payloads.get(c).chunkPosition())) {
          throw new IllegalStateException(
              "hash join " + id + " payload " + payloadNames.get(c) + " is in an unflat group");
        }
      }
      this.listChunks = new DataChunk[lists.size()];
      this.listViews = new VectorView[lists.size()][];
      this.listPositions = new int[lists.size()][];
      for (int g = 0; g < listChunks.length; g++) {
        listChunks[g] = worker.chunk(lists.get(g).getFirst().chunkPosition());
        listViews[g] = new VectorView[lists.get(g).size()];
        listPositions[g] = HeapScratch.emptyInts();
      }
      this.keyViews = new VectorView[keys.size()];
      this.payloadViews = new VectorView[payloads.size()];
      this.keyFlat = new int[keys.size()];
      this.payloadFlat = new int[payloads.size()];
      this.tupleCapacity = unflatKeyChunk == null ? 1 : unflatKeyChunk.capacity();
      this.listCounts = new int[lists.size()];
      DataChunk scratch = DataChunk.create(tupleCapacity, worker.governor(), worker.scope());
      try {
        ValueVector hashVector =
            ValueVector.allocate(
                VectorLayout.fixedWidth(8, false),
                tupleCapacity,
                scratch.state(),
                worker.governor(),
                worker.scope());
        try {
          scratch.setVector(0, hashVector);
        } catch (RuntimeException | Error failure) {
          hashVector.close();
          throw failure;
        }
        hashVector.setBaseAndCount(0, tupleCapacity);
        this.hashes = hashVector;
        this.partitions =
            table.openPartitions(
                worker.governor(), worker.workerIndex(), pipelineId(), tupleCapacity);
        OperatorSpill spill = table.joinSpill();
        if (spill != null) {
          HashTableConsumer spilling =
              new HashTableConsumer(
                  "join build",
                  spill,
                  worker.workerIndex(),
                  new HashTable.WorkerPartitions[] {partitions},
                  tupleCapacity);
          spill.register(spilling);
          consumer = spilling;
        }
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = Cleanup.close(partitions, null);
        cleanup = Cleanup.close(scratch, cleanup);
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
      this.hashScratch = scratch;
      this.nestedKeys = table.newNestedKeys(worker.governor());
    }

    private int pipelineId() {
      return worker.pipeline().id();
    }

    private boolean flat(int chunkPosition) {
      ResultSetDescriptor.ChunkDescriptor chunk = descriptor.chunks().get(chunkPosition);
      return chunk.flat() || chunk.singleState();
    }

    @Override
    public void execute() {
      long start = System.nanoTime();
      try {
        while (input.getNextTuple()) {
          worker.checkCancelled(id);
          KeyHashStage stage = (KeyHashStage) tap.stage();
          long started = tap.start();
          append(stage);
          tap.end(started);
          profile.add(QueryProfile.Metric.BATCHES, id, 1);
        }
      } catch (QueryExecutionException failure) {
        throw failure;
      } catch (RuntimeException failure) {
        throw QueryExecutionException.failed(failure, id, worker.pipeline().id());
      } finally {
        profile.add(QueryProfile.Metric.TIME_NANOS, id, System.nanoTime() - start);
      }
    }

    /** One batch; {@code stage} hashes the keys when bound, else the interpreted path. */
    private void append(KeyHashStage stage) {
      for (int k = 0; k < keyViews.length; k++) {
        keyViews[k] = keyChunks[k].vector(keys.get(k).vectorPosition()).view();
        keyFlat[k] = keyChunks[k] == unflatKeyChunk ? -1 : flatPosition(keyChunks[k]);
        if (keyFlat[k] >= 0 && keyViews[k].mayHaveNulls() && !keyViews[k].isValid(keyFlat[k])) {
          return;
        }
      }
      int count;
      if (unflatKeyChunk == null) {
        tuples = HeapScratch.ensure(tuples, 1, tupleCapacity);
        tuples[0] = 0;
        count = 1;
      } else {
        count = 0;
        SelectionVector selection = unflatKeyChunk.state().selection();
        tuples = HeapScratch.ensure(tuples, (int) selection.selectedCount(), tupleCapacity);
        cursor.reset(selection);
        for (int position = cursor.next(); position >= 0; position = cursor.next()) {
          tuples[count++] = position;
        }
      }
      if (count == 0) {
        return;
      }
      for (int g = 0; g < listChunks.length; g++) {
        SelectionVector listSelection = listChunks[g].state().selection();
        listPositions[g] =
            HeapScratch.ensure(
                listPositions[g], (int) listSelection.selectedCount(), listChunks[g].capacity());
        cursor.reset(listSelection);
        int selected = 0;
        for (int position = cursor.next(); position >= 0; position = cursor.next()) {
          listPositions[g][selected++] = position;
        }
        if (selected == 0) {
          return;
        }
        listCounts[g] = selected;
        for (int column = 0; column < listViews[g].length; column++) {
          listViews[g][column] =
              listChunks[g].vector(lists.get(g).get(column).vectorPosition()).view();
        }
      }
      if (consumer != null) {
        // List payloads grow their stores by their elements, not by the tuples: measure each batch.
        consumer.checkGrant(listChunks.length == 0 ? count : Integer.MAX_VALUE);
      }
      if (sortColumn >= 0) {
        sortList();
      }
      for (int c = 0; c < payloadViews.length; c++) {
        payloadViews[c] = payloadChunks[c].vector(payloads.get(c).vectorPosition()).view();
        payloadFlat[c] = payloadChunks[c] == unflatKeyChunk ? -1 : flatPosition(payloadChunks[c]);
      }
      VectorView hashView = hashes.view();
      if (stage != null) {
        stage.hashKeys(keyViews, keyFlat, tuples, count, hashView);
        tap.generated(count);
      } else {
        hashKeys(hashView, count);
      }
      long multiplicity = worker.resultSet().multiplicity();
      int stored =
          partitions.append(
              keyViews,
              keyFlat,
              hashView,
              payloadViews,
              payloadFlat,
              tuples,
              count,
              listViews,
              listPositions,
              listCounts,
              multiplicity);
      profile.add(QueryProfile.Metric.BUILD_ROWS, id, stored * multiplicity);
    }

    /** Native {@code sortSelectedPos}: the intersect list's positions in ascending ID order. */
    private void sortList() {
      int count = listCounts[0];
      int capacity = listChunks[0].capacity();
      sortTables = HeapScratch.ensure(sortTables, count, capacity);
      sortOffsets = HeapScratch.ensure(sortOffsets, count, capacity);
      IdListSort.sort(listPositions[0], count, listViews[0][sortColumn], sortTables, sortOffsets);
    }

    /**
     * Writes the combined hash of tuple {@code t}'s keys at {@code hashView} row {@code tuples[t]},
     * keys combined left to right. An unflat key hashes its whole selection, null rows included;
     * the table never stores those rows.
     */
    private void hashKeys(VectorView hashView, int count) {
      if (!idKeys) {
        hashValueKeys(hashView, count);
        return;
      }
      for (int k = 0; k < keyViews.length; k++) {
        if (keyFlat[k] < 0) {
          ValueVector key = unflatKeyChunk.vector(keys.get(k).vectorPosition());
          if (k == 0) {
            VectorHashFunctions.computeHash(
                KeyType.INTERNAL_ID,
                key,
                unflatKeyChunk.state().selection(),
                hashView,
                worker.execution().options().vectorIdHash());
          } else {
            VectorHashFunctions.combineHash(
                KeyType.INTERNAL_ID, key, unflatKeyChunk.state().selection(), hashView);
          }
          continue;
        }
        long keyHash =
            HashDefinitions.hashInternalId(
                keyViews[k].tableIdAt(keyFlat[k]), keyViews[k].offsetAt(keyFlat[k]));
        if (k == 0) {
          for (int t = 0; t < count; t++) {
            hashView.setLong(tuples[t], keyHash);
          }
        } else {
          for (int t = 0; t < count; t++) {
            int tuple = tuples[t];
            hashView.setLong(tuple, HashDefinitions.combine(hashView.getLong(tuple), keyHash));
          }
        }
      }
    }

    /** {@link #hashKeys} over keys of any scalar key type, the table's key shapes. */
    private void hashValueKeys(VectorView hashView, int count) {
      for (int k = 0; k < keyViews.length; k++) {
        KeyShape shape = table.keyShape(k);
        if (keyFlat[k] < 0) {
          ValueVector key = unflatKeyChunk.vector(keys.get(k).vectorPosition());
          SelectionVector selection = unflatKeyChunk.state().selection();
          if (k == 0) {
            VectorHashFunctions.computeHash(shape, nestedKeys[k], key, selection, hashView);
          } else {
            VectorHashFunctions.combineHash(shape, nestedKeys[k], key, selection, hashView);
          }
          continue;
        }
        long keyHash = VectorHashFunctions.hashAt(shape, nestedKeys[k], keyViews[k], keyFlat[k]);
        if (k == 0) {
          for (int t = 0; t < count; t++) {
            hashView.setLong(tuples[t], keyHash);
          }
        } else {
          for (int t = 0; t < count; t++) {
            int tuple = tuples[t];
            hashView.setLong(tuple, HashDefinitions.combine(hashView.getLong(tuple), keyHash));
          }
        }
      }
    }

    private static int flatPosition(DataChunk chunk) {
      DataChunkState state = chunk.state();
      return state.selection().lastPosition();
    }

    @Override
    public void combine() {
      if (consumer != null) {
        // The rest of the worker's partitions become runs; the consumer stays registered until
        // the table drops them.
        consumer.finishSink();
        consumer = null;
      }
      table.publish(worker.workerIndex(), partitions);
      partitions = null;
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      if (consumer != null) {
        // The sink did not combine: its runs are dropped before its partitions close.
        HashTableConsumer open = consumer;
        consumer = null;
        failure = table.joinSpill().drop(open, null);
      }
      if (partitions != null) {
        HashTable.WorkerPartitions open = partitions;
        partitions = null;
        failure = Cleanup.close(open, failure);
      }
      failure = Cleanup.close(hashScratch, failure);
      failure = HashTable.closeNestedKeys(nestedKeys, failure);
      failure = Cleanup.close(tap, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
