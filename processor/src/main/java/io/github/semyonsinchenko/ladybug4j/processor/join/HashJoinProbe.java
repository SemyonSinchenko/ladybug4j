package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorKeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStageTap;
import io.github.semyonsinchenko.ladybug4j.processor.PassFilter;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSet;
import io.github.semyonsinchenko.ladybug4j.processor.SavedSelection;
import io.github.semyonsinchenko.ladybug4j.processor.SelectionEdits;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.VectorLayouts;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.KeyHashStage;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.scan.TableColumnGather;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The hash-join probe: native {@code HashJoinProbe} ({@code
 * src/processor/operator/hash_join/hash_join_probe.cpp}) for inner joins on node internal IDs. Its
 * children are the probe input and the {@link HashJoinBuild} sink, whose pipeline is finalized
 * before this operator's pipeline starts; every worker borrows the one finalized {@link HashTable}
 * and walks it by {@code long} entry handles, {@link HashTable#NO_ENTRY} meaning no match.
 *
 * <p>Two output shapes, fixed at mapping time:
 *
 * <ul>
 *   <li>An unflat key is looked up at every selected position; the first match is kept and the key
 *       group's selection is refined in place to the matched positions, whose build payloads are
 *       written into vectors this operator owns in the key group's chunk. Nothing else is copied.
 *   <li>Flat keys walk the whole chain; each output batch carries one match, its flat payloads at
 *       the flat positions and each list payload group restored as an unflat group. The walk
 *       resumes across batches, and every emitted match counts as a flattened row.
 * </ul>
 *
 * <p>Null keys match nothing. The key group's selection is saved after each child pull and restored
 * before the next, as native {@code saveSelVector}/{@code restoreSelVector} do. Batches without a
 * match are skipped.
 *
 * <p>A left join always has flat keys. A probe tuple without a match, including one with a null key
 * or over an empty table, emits one batch whose payload columns are null, as native {@code
 * getLeftJoinResult} does; its internal-ID payload vectors are therefore nullable.
 *
 * <p>A mark join emits every probe batch once with a non-null {@code BOOL} mark in the first key's
 * group and no payload, as native {@code getMarkJoinResult} does: true when the key has a match,
 * false otherwise, for a null key, and over an empty table. With flat keys the chain walk stops at
 * the first match. An unflat key, over a unique build key, is looked up at every selected position
 * and marked there; the selection is never changed. Native drops a null unflat key from the
 * selection instead.
 *
 * <p>A count join always has flat keys and emits every probe tuple once: with its one aggregated
 * build tuple's count, or {@code 0} when the key has no match, is null, or the table is empty, as
 * native {@code getCountJoinResult} does.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); scratch vectors and arrays are
 * worker-local, sized once to the vector capacity and reused for every batch.
 */
public final class HashJoinProbe implements PhysicalOperator {

  /** The flat payload bytes a probe state sums before adding them to the shared metrics. */
  private static final long COPY_FLUSH_BYTES = 1L << 20;

  /** The native join types this probe implements. */
  public enum Mode {
    INNER,
    LEFT,
    MARK,
    COUNT
  }

  private final int id;
  private final PhysicalOperator probe;
  private final HashJoinBuild build;
  private final List<String> keyNames;
  private final List<DataPos> keys;
  private final boolean unflatKey;
  private final List<DataPos> payloadOutputs;
  private final List<List<DataPos>> listOutputs;
  private final int flatGroupChunk;
  private final boolean flatGroupSingleState;
  // An inner join whose every payload is in the unflat new group: a flat probe tuple's matches
  // fill that group, a batch of them at a time.
  private final boolean batchedMatches;
  private final String sipDirection;
  private final int[] outputScope;
  private final Mode mode;
  private final DataPos markOutput;
  private final int hash;

  /**
   * @param keys the probe keys' data positions, in build key order
   * @param unflatKey whether the single key is unflat: first-match output (native {@code
   *     matchUnFlatKey}); otherwise every key is flat
   * @param payloadOutputs the output position of each flat build payload column
   * @param listOutputs the output positions of each list payload group's columns
   * @param flatGroupChunk the chunk of the new group holding flat payloads of non-key build groups,
   *     and of key build groups when the schema batches flat matches, or -1
   * @param flatGroupSingleState whether that group is single-state (otherwise unflat with one row)
   * @param batchMatches whether the join was marked to batch flat matches; they are batched when
   *     every payload of an inner join is in the unflat new group and no list payload exists
   * @param mode the join type: an unmatched left tuple is null-extended, a mark join writes its
   *     mark and no payload, a count join writes {@code 0} for an unmatched tuple
   * @param markOutput the mark's position in the first key's group for a mark join, else {@code
   *     null}
   */
  public HashJoinProbe(
      int id,
      PhysicalOperator probe,
      HashJoinBuild build,
      List<String> keyNames,
      List<DataPos> keys,
      boolean unflatKey,
      List<DataPos> payloadOutputs,
      List<List<DataPos>> listOutputs,
      int flatGroupChunk,
      boolean flatGroupSingleState,
      boolean batchMatches,
      String sipDirection,
      int[] outputScope,
      Mode mode,
      DataPos markOutput) {
    if ((mode == Mode.LEFT || mode == Mode.COUNT) && unflatKey) {
      throw new IllegalArgumentException("a " + mode + " join probes flat keys");
    }
    if ((mode == Mode.MARK) != (markOutput != null)) {
      throw new IllegalArgumentException("a mark join, and only it, has a mark output");
    }
    if (mode == Mode.MARK && (!payloadOutputs.isEmpty() || !listOutputs.isEmpty())) {
      throw new IllegalArgumentException("a mark join has no build payload");
    }
    this.id = id;
    this.probe = probe;
    this.build = build;
    this.keyNames = List.copyOf(keyNames);
    this.keys = List.copyOf(keys);
    this.unflatKey = unflatKey;
    this.payloadOutputs = List.copyOf(payloadOutputs);
    List<List<DataPos>> copies = new ArrayList<>();
    for (List<DataPos> list : listOutputs) {
      copies.add(List.copyOf(list));
    }
    this.listOutputs = List.copyOf(copies);
    this.flatGroupChunk = flatGroupChunk;
    this.flatGroupSingleState = flatGroupSingleState;
    boolean allInGroup = !payloadOutputs.isEmpty();
    for (DataPos output : payloadOutputs) {
      allInGroup &= output.chunkPosition() == flatGroupChunk;
    }
    this.batchedMatches =
        batchMatches
            && mode == Mode.INNER
            && !unflatKey
            && flatGroupChunk >= 0
            && !flatGroupSingleState
            && listOutputs.isEmpty()
            && allInGroup;
    this.sipDirection = sipDirection;
    this.outputScope = outputScope.clone();
    this.mode = mode;
    this.markOutput = markOutput;
    this.hash = 31 * id + PhysicalOperatorType.HASH_JOIN_PROBE.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  /** The join type this probe implements. */
  public Mode mode() {
    return mode;
  }

  @Override
  public int[] sharedStateReads() {
    return new int[] {build.id()};
  }

  /** A probe that emits a flat probe tuple's matches one per batch, as native does. */
  public HashJoinProbe(
      int id,
      PhysicalOperator probe,
      HashJoinBuild build,
      List<String> keyNames,
      List<DataPos> keys,
      boolean unflatKey,
      List<DataPos> payloadOutputs,
      List<List<DataPos>> listOutputs,
      int flatGroupChunk,
      boolean flatGroupSingleState,
      String sipDirection,
      int[] outputScope,
      Mode mode,
      DataPos markOutput) {
    this(
        id,
        probe,
        build,
        keyNames,
        keys,
        unflatKey,
        payloadOutputs,
        listOutputs,
        flatGroupChunk,
        flatGroupSingleState,
        false,
        sipDirection,
        outputScope,
        mode,
        markOutput);
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.HASH_JOIN_PROBE;
  }

  /** The probe input first, then the build sink, whose pipeline is a dependency. */
  @Override
  public List<PhysicalOperator> children() {
    return List.of(probe, build);
  }

  HashJoinBuild build() {
    return build;
  }

  /**
   * Whether the probe hashes one unflat key per batch, the one probe shape a generated key hash
   * stage serves; a flat-key probe hashes once per probe tuple.
   */
  public boolean hashesUnflatKey() {
    return unflatKey;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    HashTable shared = (HashTable) worker.execution().sharedState(build.id());
    // A spilled join probes the table of the current pass, with its filter.
    HashTable table = shared.probeTable();
    PassFilter filter = shared.probeFilter();
    if (!table.isFinalized()) {
      throw new IllegalStateException(
          "hash join probe " + id + " started before build " + build.id() + " was finalized");
    }
    return unflatKey
        ? new UnflatKeyState(worker, input, table, filter)
        : new FlatKeyState(worker, input, table, filter);
  }

  @Override
  public String describe() {
    List<String> lists = new ArrayList<>();
    for (List<DataPos> list : listOutputs) {
      lists.add(PhysicalPlan.positions(list));
    }
    return "keys="
        + keyNames
        + " at "
        + PhysicalPlan.positions(keys)
        + (unflatKey ? " key=unflat" : " key=flat")
        + " build=#"
        + build.id()
        + " payloads->"
        + PhysicalPlan.positions(payloadOutputs)
        + " lists->"
        + lists
        + (flatGroupChunk >= 0
            ? " flatGroup=chunk "
                + flatGroupChunk
                + (flatGroupSingleState ? " single-state" : "")
                + (batchedMatches ? " batched" : "")
            : "")
        + " sip="
        + sipDirection
        + (mode == Mode.INNER ? "" : " join=" + mode)
        + (markOutput == null ? "" : " mark->" + PhysicalPlan.positions(List.of(markOutput)));
  }

  /** The output layout of a payload: a left join null-extends, so its internal IDs are nullable. */
  private VectorLayout outputLayout(VectorLayout payload) {
    return mode == Mode.LEFT
            && payload.form() == VectorLayout.Form.INTERNAL_ID
            && !payload.nullable()
        ? VectorLayout.internalId(true)
        : payload;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  /** The state shared by both output shapes: the borrowed table and the payload output vectors. */
  /** The flat position of the probe's one unflat key, for a key hash stage: none. */
  private static final int[] NO_FLAT = {-1};

  private abstract class ProbeState extends StreamingState {

    final OperatorLocalState input;
    final HashTable table;
    // The pass's filter of a spilled join; null when every tuple is probed.
    final PassFilter filter;
    final DataChunk[] chunks;
    final MemoryMetrics metrics;
    final ValueVector[] payloadVectors;
    final DataChunk[] payloadChunks;
    final ValueForm[] payloadForms;
    final TableColumnGather.Nested[] payloadNested;
    // A mark join's non-null BOOL mark, in the first key's chunk; null for other joins.
    final ValueVector markVector;
    // Flat payload bytes copied and not yet added to the shared metrics.
    private long unrecordedCopies;

    ProbeState(WorkerContext worker, OperatorLocalState input, HashTable table, PassFilter filter) {
      super(id, worker);
      // The probe keys have the build's key types; a table of another key schema cannot be probed.
      table.requireProbeKeys(build.keyTypes());
      this.input = input;
      this.table = table;
      this.filter = filter;
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      this.metrics = worker.governor().metrics();
      List<VectorLayout> layouts = build.payloadLayouts();
      this.payloadVectors = new ValueVector[layouts.size()];
      this.payloadChunks = new DataChunk[layouts.size()];
      this.payloadForms = new ValueForm[layouts.size()];
      this.payloadNested = new TableColumnGather.Nested[layouts.size()];
      for (int c = 0; c < payloadVectors.length; c++) {
        DataPos position = payloadOutputs.get(c);
        payloadChunks[c] = worker.chunk(position.chunkPosition());
        payloadVectors[c] =
            install(payloadChunks[c], position.vectorPosition(), outputLayout(layouts.get(c)));
        payloadForms[c] = ValueForm.of(layouts.get(c));
        payloadNested[c] = TableColumnGather.nested(layouts.get(c), worker.governor());
      }
      this.markVector =
          markOutput == null
              ? null
              : install(
                  worker.chunk(markOutput.chunkPosition()),
                  markOutput.vectorPosition(),
                  VectorLayout.booleanLayout(false));
    }

    @Override
    public void close() {
      flushCopies();
      RuntimeException failure = null;
      for (TableColumnGather.Nested nested : payloadNested) {
        failure = Cleanup.close(nested, failure);
      }
      if (failure != null) {
        throw failure;
      }
    }

    /**
     * Installs a vector of {@code layout} into {@code slot} of {@code chunk}, or takes the one a
     * statement-retained chunk already holds there; the chunk, and so the worker's result set,
     * closes it with the task.
     */
    final ValueVector install(DataChunk chunk, int slot, VectorLayout layout) {
      return VectorLayouts.installAt(chunk, new int[] {slot}, List.of(layout), worker)[0];
    }

    final long writePayload(int column, long[] rows, int[] positions, int count, int window) {
      return TableColumnGather.write(
          table,
          TableColumnGather.Part.PAYLOAD,
          payloadForms[column],
          column,
          rows,
          positions,
          count,
          payloadVectors[column],
          window,
          payloadNested[column],
          metrics);
    }

    final long writeFlatPayload(int column, long row, int position, int window) {
      return TableColumnGather.writeFlat(
          table,
          TableColumnGather.Part.PAYLOAD,
          payloadForms[column],
          column,
          row,
          position,
          payloadVectors[column],
          window,
          payloadNested[column]);
    }

    /**
     * Counts the payload and list bytes copied for one emitted tuple; they reach the shared memory
     * metrics in sums of at least {@link #COPY_FLUSH_BYTES} and when the state closes, not per
     * tuple.
     */
    final void recordFlatCopy(long bytes) {
      unrecordedCopies += bytes;
      if (unrecordedCopies >= COPY_FLUSH_BYTES) {
        flushCopies();
      }
    }

    private void flushCopies() {
      if (unrecordedCopies > 0) {
        metrics.recordCopy(CopyReason.RESULT, unrecordedCopies);
        unrecordedCopies = 0;
      }
    }
  }

  /** Native {@code getMatchedTuplesForUnFlatKey}: first match per selected key position. */
  private final class UnflatKeyState extends ProbeState {

    private final DataChunk keyChunk;
    private final ValueVector keyVector;
    private final SavedSelection saved;
    private final int capacity;
    // Heap scratch grows once per batch in probe(): matchRow to the key domain, the rest to the
    // selected count, at most the key chunk capacity.
    private long[] matchRow = HeapScratch.emptyLongs();
    private int[] activePositions = HeapScratch.emptyInts();
    private long[] activeRows = HeapScratch.emptyLongs();
    private int[] candidatePositions = HeapScratch.emptyInts();
    private long[] candidateRows = HeapScratch.emptyLongs();
    private int[] matchedPositions = HeapScratch.emptyInts();
    private long[] matchedRows = HeapScratch.emptyLongs();
    private final DataChunk scratch;
    private final ValueVector hashes;
    private final ValueVector buildKeys;
    private final ValueVector equal;
    private final MemoryOwner positionsOwner;
    private final BufferLease positionsLease;
    private final MemorySegment probePositions;
    private final MemorySegment buildPositions;
    private final OperatorStageTap tap;
    // The saved positions as an array for a bound key hash stage; grows once per batch.
    private int[] stageTuples = HeapScratch.emptyInts();
    private final VectorView[] stageKeys = new VectorView[1];
    private boolean holding;
    // With a pass filter: the saved positions the pass decides; grows once per batch.
    private int[] passPositions = HeapScratch.emptyInts();
    private int passCount;

    UnflatKeyState(
        WorkerContext worker, OperatorLocalState input, HashTable table, PassFilter filter) {
      super(worker, input, table, filter);
      this.tap = new OperatorStageTap(worker, operatorId);
      DataPos key = keys.getFirst();
      this.keyChunk = worker.chunk(key.chunkPosition());
      this.keyVector = keyChunk.vector(key.vectorPosition());
      int capacity = keyChunk.capacity();
      this.capacity = capacity;
      this.saved = new SavedSelection(capacity);
      DataChunk scratchChunk = null;
      MemoryOwner owner = null;
      BufferLease lease = null;
      try {
        scratchChunk = DataChunk.create(capacity, worker.governor(), worker.scope());
        // install closes a vector its chunk did not accept; the chunk closes the accepted ones.
        ValueVector hashVector = install(scratchChunk, 0, VectorLayout.fixedWidth(8, false));
        // The equality kernel requires both key vectors to share one layout.
        ValueVector idVector = install(scratchChunk, 1, keyVector.layout());
        ValueVector boolVector = install(scratchChunk, 2, VectorLayout.booleanLayout(false));
        hashVector.setBaseAndCount(0, capacity);
        idVector.setBaseAndCount(0, capacity);
        boolVector.setBaseAndCount(0, capacity);
        ScratchBuffers.Allocation positionsScratch =
            ScratchBuffers.allocate(
                2L * capacity * Integer.BYTES, worker.governor(), worker.scope());
        owner = positionsScratch.owner();
        lease = positionsScratch.lease();
        this.hashes = hashVector;
        this.buildKeys = idVector;
        this.equal = boolVector;
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = Cleanup.close(lease, null);
        cleanup = Cleanup.close(owner, cleanup);
        cleanup = Cleanup.close(scratchChunk, cleanup);
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
      this.scratch = scratchChunk;
      this.positionsOwner = owner;
      this.positionsLease = lease;
      MemorySegment positions = lease.segment();
      this.probePositions = positions.asSlice(0, (long) capacity * Integer.BYTES);
      this.buildPositions = positions.asSlice((long) capacity * Integer.BYTES);
      for (int i = 0; i < capacity; i++) {
        buildPositions.setAtIndex(NativeLayouts.LE_INT, i, i);
      }
    }

    @Override
    public boolean next() {
      while (true) {
        if (holding) {
          saved.restore(keyChunk);
          holding = false;
        }
        if (!input.getNextTuple()) {
          return false;
        }
        saved.save(keyChunk);
        holding = true;
        // The tap times the probe's own work only, never the input pull above.
        KeyHashStage stage = (KeyHashStage) tap.stage();
        long started = tap.start();
        boolean emitted = emit(stage);
        tap.end(started);
        if (emitted) {
          return true;
        }
      }
    }

    /** Probes the saved batch and writes its output; false when nothing matched. */
    private boolean emit(KeyHashStage stage) {
      if (filter != null && filterPass() == 0) {
        return false;
      }
      int matched = probe(stage);
      if (mode == Mode.MARK) {
        if (filter != null && passCount < saved.selected()) {
          refineSelection(passPositions, passCount);
        }
        writeMarks(matched);
        return true;
      }
      if (matched == 0) {
        return false;
      }
      if (matched < saved.selected()) {
        refineSelection(matchedPositions, matched);
      }
      int window = keyChunk.state().selection().domainCount();
      long copied = 0;
      for (int c = 0; c < payloadVectors.length; c++) {
        copied += writePayload(c, matchedRows, matchedPositions, matched, window);
      }
      profile.add(QueryProfile.Metric.MATCHES, operatorId, matched);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, matched);
      profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
      return true;
    }

    /**
     * The saved positions the pass decides, into {@link #passPositions}: those whose key hash the
     * filter keeps, and null keys in the first pass. Returns their count.
     */
    private int filterPass() {
      int selected = saved.selected();
      passPositions = HeapScratch.ensure(passPositions, selected, capacity);
      VectorHashFunctions.computeHash(
          KeyType.INTERNAL_ID,
          keyVector,
          keyChunk.state().selection(),
          hashes.view(),
          worker.execution().options().vectorIdHash());
      VectorView keyView = keyVector.view();
      VectorView hashView = hashes.view();
      boolean nullable = keyView.mayHaveNulls();
      boolean nullKeys = filter.nullKeys();
      int count = 0;
      for (int i = 0; i < selected; i++) {
        int position = saved.position(i);
        boolean decided =
            nullable && !keyView.isValid(position)
                ? nullKeys
                : filter.keeps(hashView.getLong(position));
        if (decided) {
          passPositions[count++] = position;
        }
      }
      passCount = count;
      return count;
    }

    /** The probed positions: every saved one, or the pass's with a filter. */
    private int selected() {
      return filter == null ? saved.selected() : passCount;
    }

    private int position(int i) {
      return filter == null ? saved.position(i) : passPositions[i];
    }

    /**
     * Native {@code getMarkJoinResult} over an unflat key: every probed position's mark, true
     * exactly when it matched; without a filter the selection stays as it is.
     */
    private void writeMarks(int matched) {
      int selected = selected();
      int window = keyChunk.state().selection().domainCount();
      markVector.setBaseAndCount(0, window);
      VectorView marks = markVector.openWriteView(0, window);
      for (int i = 0; i < selected; i++) {
        int position = position(i);
        marks.setBoolean(position, matchRow[position] >= 0);
      }
      profile.add(QueryProfile.Metric.MATCHES, operatorId, matched);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, selected);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
    }

    /** Looks every saved position up; fills the matched positions and rows in ascending order. */
    private int probe(KeyHashStage stage) {
      int selected = selected();
      ensureScratch(selected, keyChunk.state().selection().domainCount());
      VectorView keyView = keyVector.view();
      boolean nullable = keyView.mayHaveNulls();
      int probed = 0;
      switch (table.variant()) {
        case EMPTY -> {
          for (int i = 0; i < selected; i++) {
            int position = position(i);
            matchRow[position] = HashTable.NO_ENTRY;
            if (!nullable || keyView.isValid(position)) {
              probed++;
            }
          }
          profile.add(QueryProfile.Metric.PROBE_ROWS, operatorId, probed);
          return 0;
        }
        case DIRECT -> {
          for (int i = 0; i < selected; i++) {
            int position = position(i);
            matchRow[position] = HashTable.NO_ENTRY;
            if (nullable && !keyView.isValid(position)) {
              continue;
            }
            probed++;
            matchRow[position] =
                table.directEntry(keyView.tableIdAt(position), keyView.offsetAt(position));
          }
        }
        case CHAINED -> probed = probeChained(selected, keyView, nullable, stage);
        case RUNS -> throw new IllegalStateException("a join table is never finalized as runs");
      }
      profile.add(QueryProfile.Metric.PROBE_ROWS, operatorId, probed);
      int matched = 0;
      for (int i = 0; i < selected; i++) {
        int position = position(i);
        long row = matchRow[position];
        if (row >= 0) {
          matchedPositions[matched] = position;
          matchedRows[matched] = row;
          matched++;
        }
      }
      return matched;
    }

    private void ensureScratch(int selected, int domain) {
      matchRow = HeapScratch.ensure(matchRow, domain, capacity);
      activePositions = HeapScratch.ensure(activePositions, selected, capacity);
      activeRows = HeapScratch.ensure(activeRows, selected, capacity);
      candidatePositions = HeapScratch.ensure(candidatePositions, selected, capacity);
      candidateRows = HeapScratch.ensure(candidateRows, selected, capacity);
      matchedPositions = HeapScratch.ensure(matchedPositions, selected, capacity);
      matchedRows = HeapScratch.ensure(matchedRows, selected, capacity);
    }

    /**
     * Phases: hash every selected key; locate each chain head from its directory word alone,
     * through the tag filter; then, round by round, advance every live chain one row: rows with an
     * equal hash are gathered and compared with the vector key equality, the others and the unequal
     * ones move to their next row. Each phase touches one independent row per position, so the CPU
     * overlaps the cache misses of different positions.
     */
    private int probeChained(
        int selected, VectorView keyView, boolean nullable, KeyHashStage stage) {
      VectorView hashView = hashes.view();
      if (stage != null) {
        stageTuples = HeapScratch.ensure(stageTuples, selected, capacity);
        for (int i = 0; i < selected; i++) {
          stageTuples[i] = position(i);
        }
        stageKeys[0] = keyView;
        stage.hashKeys(stageKeys, NO_FLAT, stageTuples, selected, hashView);
        tap.generated(selected);
      } else {
        VectorHashFunctions.computeHash(
            KeyType.INTERNAL_ID,
            keyVector,
            keyChunk.state().selection(),
            hashView,
            worker.execution().options().vectorIdHash());
      }
      int probed = 0;
      int active = 0;
      for (int i = 0; i < selected; i++) {
        int position = position(i);
        matchRow[position] = HashTable.NO_ENTRY;
        if (nullable && !keyView.isValid(position)) {
          continue;
        }
        probed++;
        long row = table.first(hashView.getLong(position));
        if (row >= 0) {
          activePositions[active] = position;
          activeRows[active] = row;
          active++;
        }
      }
      if (active == 0) {
        return probed;
      }
      // One write view and one read view per batch, however long the chains are.
      VectorView gathered = buildKeys.openWriteView(0, buildKeys.capacity());
      VectorView equalView = equal.view();
      while (active > 0) {
        int candidates = 0;
        int remaining = 0;
        for (int j = 0; j < active; j++) {
          int position = activePositions[j];
          long row = activeRows[j];
          if (table.hash(row) == hashView.getLong(position)) {
            candidatePositions[candidates] = position;
            candidateRows[candidates] = row;
            gathered.setId(candidates, table.keyTableId(0, row), table.keyOffset(0, row));
            probePositions.setAtIndex(NativeLayouts.LE_INT, candidates, position);
            candidates++;
            continue;
          }
          row = table.next(row);
          if (row >= 0) {
            activePositions[remaining] = position;
            activeRows[remaining] = row;
            remaining++;
          }
        }
        if (candidates > 0) {
          VectorKeyEquality.equalsAt(
              KeyType.INTERNAL_ID,
              keyVector,
              probePositions,
              buildKeys,
              buildPositions,
              candidates,
              KeyEquality.JOIN,
              equalView);
          for (int j = 0; j < candidates; j++) {
            int position = candidatePositions[j];
            long row = candidateRows[j];
            if (equalView.getBoolean(j)) {
              matchRow[position] = row;
              continue;
            }
            row = table.next(row);
            if (row >= 0) {
              activePositions[remaining] = position;
              activeRows[remaining] = row;
              remaining++;
            }
          }
        }
        active = remaining;
      }
      return probed;
    }

    /**
     * Refines the key group's selection to {@code positions[0..count)}, ascending, keeping its form
     * if it can.
     */
    private void refineSelection(int[] positions, int count) {
      SelectionVector selection = keyChunk.state().selection();
      int domain = selection.domainCount();
      SelectionWriter writer = keyChunk.selectionWriter();
      if (selection.form() == SelectionForm.BITMASK) {
        MemorySegment words = writer.beginBitmask(domain);
        for (int i = 0; i < count; i++) {
          int position = positions[i];
          long at = (long) (position >>> 6) << 3;
          words.set(
              NativeLayouts.LE_LONG,
              at,
              words.get(NativeLayouts.LE_LONG, at) | (1L << (position & 63)));
        }
        writer.publishBitmask();
        return;
      }
      MemorySegment out = writer.beginIndexed(domain, count);
      for (int i = 0; i < count; i++) {
        out.setAtIndex(NativeLayouts.LE_INT, i, positions[i]);
      }
      writer.publishIndexed(count);
    }

    @Override
    public void close() {
      RuntimeException failure = Cleanup.close(tap, null);
      failure = Cleanup.close(positionsLease, failure);
      failure = Cleanup.close(positionsOwner, failure);
      failure = Cleanup.close(scratch, failure);
      try {
        super.close();
      } catch (RuntimeException closeFailure) {
        failure = failure == null ? closeFailure : Cleanup.attach(failure, closeFailure);
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  /**
   * Native {@code getMatchedTuplesForFlatKey} with one matched tuple per output batch: the chain of
   * the current probe tuple is collected up to the vector capacity at a time and emitted match by
   * match before the walk resumes.
   */
  private final class FlatKeyState extends ProbeState {

    private final DataChunk[] keyChunks;
    private final ValueVector[] keyVectors;
    private final long[] keyTables;
    private final long[] keyOffsets;
    // Keys of a join keyed on values: the current tuple's key views and flat positions, read by
    // the table's key shapes; unused when every key is a node internal ID.
    private final boolean idKeys;
    private final KeyShape[] keyShapes;
    // Per key, the nested operations of a nested value key, else null.
    private final NestedValues[] nestedKeys;
    private final VectorView[] keyViews;
    private final int[] keyPositions;
    private final long[] matches;
    // The output rows 0, 1, ... of a batch of matches; null unless matches are batched.
    private final int[] matchPositions;
    private final DataChunk flatGroup;
    // The first key's build table when every build row shares it, else -1: a probe key of another
    // table has no match, and a single key then compares its offset alone (no hash, no table load).
    private final long uniformKeyTable;
    private final DataChunk[] listChunks;
    private final ValueVector[][] listVectors;
    // Per list group, this worker's nested operations for the shared table's list buffers.
    private final NestedValues[][] listReaders;
    private int matchCount;
    private int matchIndex;
    private long cursor = HashTable.NO_ENTRY;
    private long probeHash;
    // The current probe tuple has not finished its chain yet, and whether it matched; a left join
    // null-extends a finished tuple without a match.
    private boolean tupleOpen;
    private boolean tupleMatched;
    // The run of the innermost flatten among the key chunks, or null: per run, the chain heads of
    // all its positions are loaded in independent passes so that their cache misses overlap,
    // instead of one dependent miss per flat tuple. Keys of other chunks stay on one
    // position while the run lasts.
    private final SavedSelection run;
    private final DataChunk runChunk;
    // Per key, whether it lies in the run's chunk.
    private final boolean[] keyInRun;
    // Per run-chunk position, the hash last loaded for it and that hash's chain head: a head is a
    // function of the hash alone, so a probe uses it only when its own hash equals the stored one.
    // Both grow to the highest run position seen, up to the run chunk's capacity; a position not
    // loaded yet holds hash 0 and its head.
    private long[] runHashes = new long[0];
    private long[] runHeads = new long[0];
    private final int runCapacity;
    private final VectorView[] runViews;
    private int runSaves;
    // Keeps the loads of the first chain entries alive.
    private long runTouched;
    // A weighted table's matches carry weights: each match's batch multiplicity is the probe
    // tuple's times the match's weight, and the probe tuple's is restored before the next input.
    private final boolean weighted;
    private final ResultSet resultSet;
    private long inputMultiplicity = 1;

    FlatKeyState(
        WorkerContext worker, OperatorLocalState input, HashTable table, PassFilter filter) {
      super(worker, input, table, filter);
      this.keyChunks = new DataChunk[keys.size()];
      this.keyVectors = new ValueVector[keys.size()];
      for (int k = 0; k < keys.size(); k++) {
        keyChunks[k] = worker.chunk(keys.get(k).chunkPosition());
        keyVectors[k] = keyChunks[k].vector(keys.get(k).vectorPosition());
      }
      this.keyTables = new long[keys.size()];
      this.keyOffsets = new long[keys.size()];
      this.idKeys = build.idKeys();
      this.keyShapes = new KeyShape[keys.size()];
      for (int k = 0; k < keyShapes.length; k++) {
        keyShapes[k] = table.keyShape(k);
      }
      this.nestedKeys = idKeys ? null : table.newNestedKeys(worker.governor());
      this.keyViews = new VectorView[keys.size()];
      this.keyPositions = new int[keys.size()];
      this.flatGroup = flatGroupChunk >= 0 ? worker.chunk(flatGroupChunk) : null;
      int capacity = keyChunks[0].capacity();
      if (batchedMatches) {
        capacity = Math.min(capacity, flatGroup.capacity());
        this.matchPositions = new int[capacity];
        for (int i = 0; i < capacity; i++) {
          matchPositions[i] = i;
        }
      } else {
        this.matchPositions = null;
      }
      this.matches = new long[capacity];
      this.uniformKeyTable = idKeys ? table.uniformKeyTableId() : -1;
      this.weighted = table.weighted() && mode != Mode.MARK;
      this.resultSet = worker.resultSet();
      int runPosition = runChunkPosition(worker, table);
      this.run = runPosition < 0 ? null : worker.flattenRun(runPosition);
      this.runChunk = run == null ? null : worker.chunk(runPosition);
      this.keyInRun = new boolean[keys.size()];
      for (int k = 0; k < keyInRun.length; k++) {
        keyInRun[k] = keys.get(k).chunkPosition() == runPosition;
      }
      this.runCapacity = run == null ? 0 : runChunk.capacity();
      this.runViews = new VectorView[run == null ? 0 : keys.size()];
      if (run != null) {
        runSaves = run.saves() - 1;
      }
      List<List<VectorLayout>> layouts = build.listLayouts();
      this.listChunks = new DataChunk[listOutputs.size()];
      this.listVectors = new ValueVector[listOutputs.size()][];
      for (int g = 0; g < listChunks.length; g++) {
        List<DataPos> outputs = listOutputs.get(g);
        listChunks[g] = worker.chunk(outputs.getFirst().chunkPosition());
        listVectors[g] = new ValueVector[outputs.size()];
        for (int column = 0; column < outputs.size(); column++) {
          listVectors[g][column] =
              install(
                  listChunks[g],
                  outputs.get(column).vectorPosition(),
                  outputLayout(layouts.get(g).get(column)));
        }
      }
      this.listReaders = new NestedValues[listChunks.length][];
      for (int g = 0; g < listChunks.length; g++) {
        listReaders[g] = RowBuffer.readers(layouts.get(g), worker.governor());
      }
    }

    @Override
    public void close() {
      RuntimeException failure = HashTable.closeNestedKeys(nestedKeys, null);
      for (NestedValues[] readers : listReaders) {
        if (readers != null) {
          failure = RowBuffer.closeReaders(readers, failure);
        }
      }
      try {
        super.close();
      } catch (RuntimeException closing) {
        if (failure == null) {
          failure = closing;
        } else {
          failure.addSuppressed(closing);
        }
      }
      if (failure != null) {
        throw failure;
      }
    }

    @Override
    public boolean next() {
      if (mode == Mode.MARK) {
        while (true) {
          if (!input.getNextTuple()) {
            return false;
          }
          boolean keyed = readKeys();
          if (filter == null || decides(keyed)) {
            emitMark(keyed && hasMatch());
            return true;
          }
        }
      }
      while (true) {
        if (matchIndex < matchCount) {
          if (batchedMatches) {
            emitMatches();
          } else {
            emit(matches[matchIndex++]);
          }
          return true;
        }
        if (cursor >= 0) {
          collect();
          continue;
        }
        if (tupleOpen) {
          tupleOpen = false;
          if (mode == Mode.LEFT && !tupleMatched) {
            emitNullExtended();
            return true;
          }
          if (mode == Mode.COUNT && !tupleMatched) {
            emitZeroCount();
            return true;
          }
        }
        if (weighted) {
          resultSet.setMultiplicity(inputMultiplicity);
        }
        if (!input.getNextTuple()) {
          return false;
        }
        if (weighted) {
          inputMultiplicity = resultSet.multiplicity();
        }
        tupleOpen = true;
        tupleMatched = false;
        matchCount = 0;
        matchIndex = 0;
        boolean keyed = readKeys();
        if (filter != null && !decides(keyed)) {
          // Another pass decides the tuple.
          tupleOpen = false;
          continue;
        }
        if (!keyed) {
          continue;
        }
        profile.add(QueryProfile.Metric.PROBE_ROWS, operatorId, 1);
        matchCount = 0;
        matchIndex = 0;
        switch (table.variant()) {
          case EMPTY -> {}
          case DIRECT -> {
            long row = table.directEntry(keyTables[0], keyOffsets[0]);
            if (row >= 0) {
              matches[matchCount++] = row;
            }
          }
          case CHAINED -> {
            if (uniformKeyTable >= 0 && keyTables[0] != uniformKeyTable) {
              cursor = HashTable.NO_ENTRY;
            } else {
              probeHash = keyHash();
              cursor = first(probeHash);
            }
          }
          case RUNS -> throw new IllegalStateException("a join table is never finalized as runs");
        }
      }
    }

    /**
     * Whether the flat keys read last match a build tuple: the first equal chain entry ends the
     * walk, since a mark needs no second match.
     */
    private boolean hasMatch() {
      profile.add(QueryProfile.Metric.PROBE_ROWS, operatorId, 1);
      return switch (table.variant()) {
        case EMPTY -> false;
        case DIRECT -> table.directEntry(keyTables[0], keyOffsets[0]) >= 0;
        case CHAINED -> {
          if (uniformKeyTable >= 0 && keyTables[0] != uniformKeyTable) {
            yield false;
          }
          long hash = keyHash();
          for (long row = first(hash); row >= 0; row = table.next(row)) {
            if (table.hash(row) == hash && keysEqual(row)) {
              yield true;
            }
          }
          yield false;
        }
        case RUNS -> throw new IllegalStateException("a join table is never finalized as runs");
      };
    }

    /** Native {@code getMarkJoinResult} over flat keys: the probe tuple with its mark. */
    private void emitMark(boolean matched) {
      SelectionVector selection = keyChunks[0].state().selection();
      markVector.setBaseAndCount(0, selection.domainCount());
      markVector.setBoolean(selection.lastPosition(), matched);
      if (matched) {
        profile.add(QueryProfile.Metric.MATCHES, operatorId, 1);
      }
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
    }

    /**
     * Native {@code getCountJoinResult} without a match: the probe tuple with a count of {@code 0}.
     * A count join's only payload is its count, merged into the key group.
     */
    private void emitZeroCount() {
      if (weighted) {
        resultSet.setMultiplicity(inputMultiplicity);
      }
      for (int c = 0; c < payloadVectors.length; c++) {
        SelectionVector selection = payloadChunks[c].state().selection();
        ValueVector count = payloadVectors[c];
        int position = selection.lastPosition();
        count.setBaseAndCount(0, selection.domainCount());
        count.setLong(position, 0);
        // The build's count column may carry a nullable layout; a written count is never null.
        if (count.layout().nullable()) {
          count.setNonNull(position);
        }
      }
      profile.add(QueryProfile.Metric.FLATTENED_ROWS, operatorId, 1);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
    }

    /** Whether the pass decides the tuple whose keys were read: by its hash, or a null key. */
    private boolean decides(boolean keyed) {
      if (!keyed) {
        return filter.nullKeys();
      }
      return filter.keeps(keyHash());
    }

    /** The combined hash of the flat keys {@link #readKeys} read last, keys left to right. */
    private long keyHash() {
      if (!idKeys) {
        long hash =
            VectorHashFunctions.hashAt(keyShapes[0], nestedKeys[0], keyViews[0], keyPositions[0]);
        for (int k = 1; k < keyShapes.length; k++) {
          hash =
              HashDefinitions.combine(
                  hash,
                  VectorHashFunctions.hashAt(
                      keyShapes[k], nestedKeys[k], keyViews[k], keyPositions[k]));
        }
        return hash;
      }
      long hash = HashDefinitions.hashInternalId(keyTables[0], keyOffsets[0]);
      for (int k = 1; k < keyTables.length; k++) {
        hash =
            HashDefinitions.combine(
                hash, HashDefinitions.hashInternalId(keyTables[k], keyOffsets[k]));
      }
      return hash;
    }

    /**
     * The chunk whose flatten run this probe loads chain heads along: the innermost flatten among
     * the key chunks of a chained table, else {@code -1}.
     */
    private int runChunkPosition(WorkerContext worker, HashTable table) {
      // Run heads are loaded for internal-ID keys only; value keys look up one tuple at a time.
      if (table.variant() != HashTable.Variant.CHAINED || !build.idKeys()) {
        return -1;
      }
      int[] chunkPositions = new int[keys.size()];
      for (int k = 0; k < chunkPositions.length; k++) {
        chunkPositions[k] = keys.get(k).chunkPosition();
      }
      return worker.innermostFlattenRun(chunkPositions);
    }

    /** The first chain entry of {@code hash}, the probe hash of the current flat tuple. */
    private long first(long hash) {
      if (run != null) {
        if (run.saves() != runSaves) {
          loadRunHeads();
        }
        int position = runChunk.state().selection().lastPosition();
        if (position < runHashes.length && runHashes[position] == hash) {
          return runHeads[position];
        }
      }
      return table.first(hash);
    }

    /**
     * Hashes the keys at every position of the new flatten run, then loads their chain heads, then
     * touches each head's first compared word, in three passes of independent loads. Keys of other
     * chunks keep the values {@link #readKeys} read for the current tuple. A position past a key
     * view's rows, or with a null key, hashes whatever its slots hold: the stored head is still
     * that hash's head, and a probe uses it only for an equal hash.
     */
    private void loadRunHeads() {
      runSaves = run.saves();
      int size = run.selected();
      if (size > 0 && run.position(size - 1) >= runHashes.length) {
        growRun(run.position(size - 1) + 1);
      }
      int limit = Integer.MAX_VALUE;
      for (int k = 0; k < runViews.length; k++) {
        runViews[k] = keyVectors[k].view();
        if (keyInRun[k]) {
          limit = Math.min(limit, runViews[k].count());
        }
      }
      hashRun(size, limit);
      for (int i = 0; i < size; i++) {
        int position = run.position(i);
        runHeads[position] = headOf(runHashes[position]);
      }
      runTouched += touchRunHeads(size);
      Arrays.fill(runViews, null);
    }

    /** Grows the run arrays to cover {@code positions} run-chunk positions, geometrically. */
    private void growRun(int positions) {
      int length = Math.min(runCapacity, Math.max(positions, Math.max(64, runHashes.length * 2)));
      int old = runHashes.length;
      runHashes = Arrays.copyOf(runHashes, length);
      runHeads = Arrays.copyOf(runHeads, length);
      Arrays.fill(runHeads, old, length, headOf(0));
    }

    /**
     * The chain head of {@code hash}, or {@link HashTable#NO_ENTRY} when a spilled join's pass does
     * not hold its partition: the pass never probes such a hash, and the partition may be released.
     */
    private long headOf(long hash) {
      return filter == null || filter.keeps(hash) ? table.first(hash) : HashTable.NO_ENTRY;
    }

    /** Hashes the run's positions; keys outside the run chunk use {@code keyTables/keyOffsets}. */
    private void hashRun(int size, int limit) {
      for (int i = 0; i < size; i++) {
        int position = run.position(i);
        if (position >= limit) {
          continue;
        }
        long hash = 0;
        for (int k = 0; k < runViews.length; k++) {
          long key =
              keyInRun[k]
                  ? HashDefinitions.hashInternalId(
                      runViews[k].tableIdAt(position), runViews[k].offsetAt(position))
                  : HashDefinitions.hashInternalId(keyTables[k], keyOffsets[k]);
          hash = k == 0 ? key : HashDefinitions.combine(hash, key);
        }
        runHashes[position] = hash;
      }
    }

    /** Loads the word the chain walk compares first for every run head that exists. */
    private long touchRunHeads(int size) {
      boolean offsetOnly = uniformKeyTable >= 0 && keyTables.length == 1;
      long touched = 0;
      for (int i = 0; i < size; i++) {
        long head = runHeads[run.position(i)];
        if (head >= 0) {
          touched += offsetOnly ? table.keyOffset(0, head) : table.hash(head);
        }
      }
      return touched;
    }

    /** Reads the flat keys; false when one is null. */
    private boolean readKeys() {
      for (int k = 0; k < keyVectors.length; k++) {
        int position = keyChunks[k].state().selection().lastPosition();
        VectorView view = keyVectors[k].view();
        if (view.mayHaveNulls() && !view.isValid(position)) {
          return false;
        }
        if (!idKeys) {
          keyViews[k] = view;
          keyPositions[k] = position;
          continue;
        }
        keyTables[k] = view.tableIdAt(position);
        keyOffsets[k] = view.offsetAt(position);
      }
      return true;
    }

    /**
     * Walks the chain from the cursor, collecting matches up to the buffer capacity; batched
     * matches of a weighted table stop before the first match of another weight, since one batch
     * carries one multiplicity.
     */
    private void collect() {
      matchCount = 0;
      matchIndex = 0;
      if (weighted && batchedMatches) {
        collectOneWeight();
        return;
      }
      long row = cursor;
      if (uniformKeyTable >= 0 && keyTables.length == 1) {
        // Equal offsets of one table are equal keys, and equal keys have equal hashes.
        long offset = keyOffsets[0];
        while (row >= 0 && matchCount < matches.length) {
          if (table.keyOffset(0, row) == offset) {
            matches[matchCount++] = row;
          }
          row = table.next(row);
        }
      } else {
        while (row >= 0 && matchCount < matches.length) {
          if (table.hash(row) == probeHash && keysEqual(row)) {
            matches[matchCount++] = row;
          }
          row = table.next(row);
        }
      }
      cursor = row;
    }

    private void collectOneWeight() {
      long row = cursor;
      long runWeight = 0;
      while (row >= 0 && matchCount < matches.length) {
        if (table.hash(row) == probeHash && keysEqual(row)) {
          long weight = table.weight(row);
          if (matchCount > 0 && weight != runWeight) {
            break;
          }
          runWeight = weight;
          matches[matchCount++] = row;
        }
        row = table.next(row);
      }
      cursor = row;
    }

    /** Sets the batch multiplicity of a match of {@code row}; see {@link #weighted}. */
    private void weigh(long row) {
      resultSet.setMultiplicity(Math.multiplyExact(inputMultiplicity, table.weight(row)));
    }

    private boolean keysEqual(long row) {
      if (!idKeys) {
        for (int k = 0; k < keyShapes.length; k++) {
          if (!table.keyEquals(k, row, keyShapes[k], keyViews[k], keyPositions[k], nestedKeys)) {
            return false;
          }
        }
        return true;
      }
      int first = 0;
      if (uniformKeyTable >= 0) {
        // The probe's first key is of the uniform build table; only its offset can differ.
        if (table.keyOffset(0, row) != keyOffsets[0]) {
          return false;
        }
        first = 1;
      }
      for (int k = first; k < keyTables.length; k++) {
        if (!ComparisonDefinitions.equalsInternalId(
            table.keyTableId(k, row), table.keyOffset(k, row), keyTables[k], keyOffsets[k])) {
          return false;
        }
      }
      return true;
    }

    /** The collected matches as one batch of the new group; the probe tuple stays flat. */
    private void emitMatches() {
      tupleMatched = true;
      int count = matchCount - matchIndex;
      if (matchIndex != 0) {
        throw new IllegalStateException("batched matches start at the first collected match");
      }
      flatGroup.reset(count);
      if (weighted) {
        weigh(matches[0]);
      }
      long copied = 0;
      for (int c = 0; c < payloadVectors.length; c++) {
        copied += writePayload(c, matches, matchPositions, count, count);
      }
      matchIndex = matchCount;
      profile.add(QueryProfile.Metric.MATCHES, operatorId, count);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, count);
      profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
    }

    private void emit(long row) {
      tupleMatched = true;
      if (weighted) {
        weigh(row);
      }
      if (flatGroup != null && !flatGroupSingleState) {
        flatGroup.reset(1);
      }
      long copied = 0;
      for (int c = 0; c < payloadVectors.length; c++) {
        DataChunk chunk = payloadChunks[c];
        if (chunk == flatGroup) {
          copied += writeFlatPayload(c, row, 0, 1);
        } else {
          SelectionVector selection = chunk.state().selection();
          copied += writeFlatPayload(c, row, selection.lastPosition(), selection.domainCount());
        }
      }
      for (int g = 0; g < listChunks.length; g++) {
        int count = table.listCount(g, row);
        listChunks[g].reset(count);
        copied +=
            table
                .list(g, row)
                .copyRowsUnrecorded(table.listStart(g, row), count, listVectors[g], listReaders[g]);
      }
      recordFlatCopy(copied);
      profile.add(QueryProfile.Metric.MATCHES, operatorId, 1);
      profile.add(QueryProfile.Metric.FLATTENED_ROWS, operatorId, 1);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
      profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
    }

    /**
     * Native {@code getLeftJoinResult} without a match: the probe tuple as it is, every flat
     * payload null at its output position and every list payload group one null entry ({@code
     * setAsSingleNullEntry}). A node or relationship value payload is null as a whole.
     */
    private void emitNullExtended() {
      if (weighted) {
        resultSet.setMultiplicity(inputMultiplicity);
      }
      if (flatGroup != null && !flatGroupSingleState) {
        flatGroup.reset(1);
      }
      for (int c = 0; c < payloadVectors.length; c++) {
        DataChunk chunk = payloadChunks[c];
        if (chunk == flatGroup) {
          TableColumnGather.writeFlatNull(
              payloadForms[c], 0, payloadVectors[c], 1, payloadNested[c]);
        } else {
          SelectionVector selection = chunk.state().selection();
          TableColumnGather.writeFlatNull(
              payloadForms[c],
              selection.lastPosition(),
              payloadVectors[c],
              selection.domainCount(),
              payloadNested[c]);
        }
      }
      for (int g = 0; g < listChunks.length; g++) {
        listChunks[g].reset(1);
        for (ValueVector vector : listVectors[g]) {
          vector.setNull(0);
        }
      }
      profile.add(QueryProfile.Metric.FLATTENED_ROWS, operatorId, 1);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
    }
  }
}
