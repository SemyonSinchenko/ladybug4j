package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import java.util.ArrayList;
import java.util.List;

/**
 * The hash-join build sink: native {@code HashJoinBuild} ({@code
 * src/processor/operator/hash_join/hash_join_build.cpp}). Each worker appends its batches into its
 * own {@link JoinHashTable.Partition}: one build tuple per selected position of the unflat key
 * group (one when every key is flat), {@code multiplicity} times, skipping null keys (design D10).
 * Unflat key columns are hashed per batch through {@link VectorHashFunctions} into a reused scratch
 * vector; a flat key, one value per batch, is hashed once and combined into every tuple (D1). Flat
 * payloads are stored per tuple; each list payload group, an unflat non-key build group, is stored
 * once per batch and referenced by its tuples. {@code combine} hands the partition to the table;
 * the table's {@code finalize} builds the probe structure once.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the join table is the execution's
 * shared state of this operator, partitions are worker-local until combined.
 */
final class HashJoinBuild implements PhysicalOperator {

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
  private final int hash;

  /**
   * @param probeId the ID of the {@link HashJoinProbe} that reads this build's table
   * @param keys the build keys' data positions; at most one lies in an unflat group
   * @param payloads the flat payload columns: in a flat group or in the unflat key group
   * @param lists the payload columns of each unflat non-key group, one list per group
   * @param uniqueKeys whether the probe emits first matches only and so needs unique build keys
   * @param rowLimit the most build rows; {@link JoinHashTable#MAX_ROWS} outside tests
   */
  HashJoinBuild(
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
    this.hash = 31 * id + PhysicalOperatorType.HASH_JOIN_BUILD.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.HASH_JOIN_BUILD;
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
    return new JoinHashTable(
        id, context, keys.size(), payloadLayouts, listLayouts, uniqueKeys, rowLimit);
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
        + " probe=#"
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
    private final JoinHashTable table;
    private final DataChunk[] keyChunks;
    private final DataChunk[] payloadChunks;
    private final DataChunk[] listChunks;
    private final DataChunk unflatKeyChunk;
    private final VectorView[] keyViews;
    private final VectorView[] payloadViews;
    private final VectorView[][] listViews;
    private final int[] keyFlat;
    private final int[] payloadFlat;
    private final int[] tuples;
    private final int[][] listPositions;
    private final long[] listStarts;
    private final int[] listCounts;
    private final SelectionCursor cursor = new SelectionCursor();
    private final DataChunk hashScratch;
    private final ValueVector hashes;
    private JoinHashTable.Partition partition;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      this.worker = worker;
      this.input = input;
      this.profile = worker.profile();
      this.table = (JoinHashTable) worker.execution().sharedState(id);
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
        listPositions[g] = new int[listChunks[g].capacity()];
      }
      this.keyViews = new VectorView[keys.size()];
      this.payloadViews = new VectorView[payloads.size()];
      this.keyFlat = new int[keys.size()];
      this.payloadFlat = new int[payloads.size()];
      this.tuples = new int[unflatKeyChunk == null ? 1 : unflatKeyChunk.capacity()];
      this.listStarts = new long[lists.size()];
      this.listCounts = new int[lists.size()];
      DataChunk scratch = DataChunk.create(tuples.length, worker.governor(), worker.scope());
      try {
        ValueVector hashVector =
            ValueVector.allocate(
                VectorLayout.fixedWidth(8, false),
                tuples.length,
                scratch.state(),
                worker.governor(),
                worker.scope());
        try {
          scratch.setVector(0, hashVector);
        } catch (RuntimeException | Error failure) {
          hashVector.close();
          throw failure;
        }
        hashVector.setBaseAndCount(0, tuples.length);
        this.hashes = hashVector;
        this.partition =
            table.openPartition(
                worker.governor(), worker.workerIndex(), pipelineId(), tuples.length);
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = Cleanup.close(scratch, null);
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
      this.hashScratch = scratch;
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
          append();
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

    private void append() {
      for (int k = 0; k < keyViews.length; k++) {
        keyViews[k] = keyChunks[k].vector(keys.get(k).vectorPosition()).view();
        keyFlat[k] = keyChunks[k] == unflatKeyChunk ? -1 : flatPosition(keyChunks[k]);
        if (keyFlat[k] >= 0 && keyViews[k].mayHaveNulls() && !keyViews[k].isValid(keyFlat[k])) {
          return;
        }
      }
      int count;
      if (unflatKeyChunk == null) {
        tuples[0] = 0;
        count = 1;
      } else {
        count = 0;
        cursor.reset(unflatKeyChunk.state().selection());
        for (int position = cursor.next(); position >= 0; position = cursor.next()) {
          if (!nullKeyAt(position)) {
            tuples[count++] = position;
          }
        }
      }
      if (count == 0) {
        return;
      }
      for (int g = 0; g < listChunks.length; g++) {
        cursor.reset(listChunks[g].state().selection());
        int selected = 0;
        for (int position = cursor.next(); position >= 0; position = cursor.next()) {
          listPositions[g][selected++] = position;
        }
        if (selected == 0) {
          return;
        }
        listCounts[g] = selected;
      }
      for (int c = 0; c < payloadViews.length; c++) {
        payloadViews[c] = payloadChunks[c].vector(payloads.get(c).vectorPosition()).view();
        payloadFlat[c] = payloadChunks[c] == unflatKeyChunk ? -1 : flatPosition(payloadChunks[c]);
      }
      for (int g = 0; g < listChunks.length; g++) {
        for (int column = 0; column < listViews[g].length; column++) {
          listViews[g][column] =
              listChunks[g].vector(lists.get(g).get(column).vectorPosition()).view();
        }
        listStarts[g] = partition.appendList(g, listViews[g], listPositions[g], listCounts[g]);
      }
      VectorView hashView = hashes.view();
      hashKeys(hashView, count);
      long multiplicity = worker.resultSet().multiplicity();
      for (long copy = 0; copy < multiplicity; copy++) {
        partition.append(
            keyViews,
            keyFlat,
            hashView,
            payloadViews,
            payloadFlat,
            tuples,
            count,
            listStarts,
            listCounts);
      }
      profile.add(QueryProfile.Metric.BUILD_ROWS, id, count * multiplicity);
    }

    /**
     * Writes the combined hash of tuple {@code t}'s keys at {@code hashView} row {@code tuples[t]},
     * keys combined left to right. An unflat key hashes its whole selection, null rows included;
     * those rows hold no tuple and are never read.
     */
    private void hashKeys(VectorView hashView, int count) {
      for (int k = 0; k < keyViews.length; k++) {
        if (keyFlat[k] < 0) {
          ValueVector key = unflatKeyChunk.vector(keys.get(k).vectorPosition());
          if (k == 0) {
            VectorHashFunctions.computeHash(
                PhysicalTypeId.INTERNAL_ID,
                key,
                unflatKeyChunk.state().selection(),
                hashView,
                worker.execution().options().vectorIdHash());
          } else {
            VectorHashFunctions.combineHash(
                PhysicalTypeId.INTERNAL_ID, key, unflatKeyChunk.state().selection(), hashView);
          }
          continue;
        }
        long keyHash =
            JoinHashTable.idHash(
                keyViews[k].tableIdAt(keyFlat[k]), keyViews[k].offsetAt(keyFlat[k]));
        if (k == 0) {
          for (int t = 0; t < count; t++) {
            hashView.setLong(tuples[t], keyHash);
          }
        } else {
          for (int t = 0; t < count; t++) {
            int tuple = tuples[t];
            hashView.setLong(tuple, JoinHashTable.combine(hashView.getLong(tuple), keyHash));
          }
        }
      }
    }

    private boolean nullKeyAt(int position) {
      for (int k = 0; k < keyViews.length; k++) {
        if (keyFlat[k] < 0 && keyViews[k].mayHaveNulls() && !keyViews[k].isValid(position)) {
          return true;
        }
      }
      return false;
    }

    private static int flatPosition(DataChunk chunk) {
      DataChunkState state = chunk.state();
      return state.selection().lastPosition();
    }

    @Override
    public void combine() {
      table.publish(worker.workerIndex(), partition);
      partition = null;
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      if (partition != null) {
        JoinHashTable.Partition open = partition;
        partition = null;
        failure = Cleanup.close(open, null);
      }
      failure = Cleanup.close(hashScratch, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
