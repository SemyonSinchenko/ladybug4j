package io.github.semyonsinchenko.ladybug4j.processor.sort;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableConsumer;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStageTap;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.Sink;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The order-by sink: native {@code OrderBy} with {@code OrderByMerge} folded into its {@link
 * OrderByScan}, or native {@code TopK} when it has a bound ({@code
 * src/processor/operator/order_by}). Each worker appends its input rows to its own {@link SortRun}:
 * the payloads of every expression in scope, with an unflat payload group stored as one factorized
 * range per row, the batch multiplicity as the row's weight, and the keys encoded by {@link
 * OrderKeys}. {@code combine} sorts the run and publishes it by worker index; finalize only records
 * the profile. The published runs stay owned by the shared state, which the result scan borrows
 * them from and releases each through.
 *
 * <p>A top-k bound {@code k = skip + limit} keeps each worker's state bounded: once a batch takes
 * the run above {@code max(10 240, 2k)} rows, as native {@code TopKBuffer::reduce} does, the worker
 * sorts it, keeps its first {@code k} rows in a fresh run, and filters later rows against the
 * {@code k}-th row's key: a row that orders at or after it cannot belong in the result under the
 * tie contract. Unlike native, a null key is an ordinary key byte here, so the filter never drops a
 * null row that belongs in the window. {@code combine} reduces the run to {@code k} rows. With
 * {@code k = 0} a worker stores nothing and stops pulling after its first batch, through the
 * ordinary end of its run.
 *
 * <p>With a spill directory, a full sort's workers are spillable consumers, and so are a top-k's
 * once {@code 2k} passes the smallest reduction threshold ({@link #topKSpills}): such a bound can
 * be the whole input (a skip of half the rows), and its state is bounded only by {@code 2k}. A
 * top-k seal keeps the first {@code k} rows of the sorted run, and the boundary starts again from
 * the next reduction, since it points into the open run. The result scan merges the sealed runs and
 * applies the window as it does for a full sort. A smaller top-k keeps its state in memory.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the published runs are the execution's
 * shared state ({@code EXECUTION_GLOBAL}); a run is worker-local until combined ({@code
 * WORKER_LOCAL}).
 */
public final class OrderBySink implements PhysicalOperator {

  /**
   * Native {@code OrderByConfig::MIN_SIZE_TO_REDUCE}, {@code TopKBuffer}'s minimum reduction
   * threshold: this many vectors of rows.
   */
  static final int MIN_REDUCE_VECTORS = 5;

  /**
   * How the sink reads its input and stores it: the flat-part payload columns (one per output slot
   * of the flat output group), each unflat payload group's columns, and the chunk whose selected
   * positions are rows, or -1 when every batch is one row.
   */
  public record Columns(
      List<DataPos> payloads,
      List<VectorLayout> payloadLayouts,
      List<List<DataPos>> lists,
      List<List<VectorLayout>> listLayouts,
      int rowChunk) {
    public Columns {
      payloads = List.copyOf(payloads);
      payloadLayouts = List.copyOf(payloadLayouts);
      lists = lists.stream().map(List::copyOf).toList();
      listLayouts = listLayouts.stream().map(List::copyOf).toList();
      if (rowChunk >= 0 && !lists.isEmpty()) {
        throw new IllegalArgumentException("a row chunk excludes unflat payload groups");
      }
    }
  }

  private final int id;
  private final PhysicalOperatorType type;
  private final PhysicalOperator child;
  private final String keyText;
  private final String payloadText;
  private final OrderKeys keys;
  private final List<DataPos> keyPositions;
  private final Columns columns;
  private final int[] inputScope;
  private final long skip;
  private final long limit;
  private final long bound;
  private final boolean generatedStage;
  private final int hash;

  /**
   * @param type {@code TOP_K} for a bounded sink, {@code ORDER_BY} for a full sort
   * @param keyText native {@code ExpressionUtil::toString} of the keys
   * @param payloadText the same of the payloads
   * @param skip the top-k skip, 0 for a full sort
   * @param limit the top-k limit, -1 for a full sort
   * @param generatedStage whether the opt-in rule {@code GeneratedTopK} marked this top-k for the
   *     generated top-k stage; false for a full sort
   */
  public OrderBySink(
      int id,
      PhysicalOperatorType type,
      PhysicalOperator child,
      String keyText,
      String payloadText,
      OrderKeys keys,
      List<DataPos> keyPositions,
      Columns columns,
      int[] inputScope,
      long skip,
      long limit,
      boolean generatedStage) {
    if (type == PhysicalOperatorType.TOP_K ? limit < 0 || skip < 0 : limit != -1 || skip != 0) {
      throw new IllegalArgumentException(type + " with skip " + skip + " and limit " + limit);
    }
    if (type != PhysicalOperatorType.TOP_K && type != PhysicalOperatorType.ORDER_BY) {
      throw new IllegalArgumentException("an order-by sink is ORDER_BY or TOP_K: " + type);
    }
    this.id = id;
    this.type = type;
    this.child = child;
    this.keyText = keyText;
    this.payloadText = payloadText;
    this.keys = keys;
    this.keyPositions = List.copyOf(keyPositions);
    this.columns = columns;
    this.inputScope = inputScope.clone();
    this.skip = skip;
    this.limit = limit;
    this.bound = type == PhysicalOperatorType.TOP_K ? Math.addExact(skip, limit) : -1;
    this.generatedStage = type == PhysicalOperatorType.TOP_K && generatedStage;
    this.hash = 31 * id + type.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return type;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public boolean isSink() {
    return true;
  }

  public OrderKeys keys() {
    return keys;
  }

  public Columns columns() {
    return columns;
  }

  String keyText() {
    return keyText;
  }

  /**
   * Whether a top-k worker pre-filters the first key against the boundary: the key is an 8-, 4-, 2-
   * or 1-byte key in the chunk whose selected positions are rows.
   */
  boolean prefiltersFirstKey() {
    return bound >= 0
        && columns.rowChunk() >= 0
        && keyPositions.getFirst().chunkPosition() == columns.rowChunk()
        && keys.firstKeyPrefilters();
  }

  /** Native {@code TopKBuffer::reduce}'s threshold for {@code k}: {@code max(5 vectors, 2k)}. */
  static long reduceThreshold(long k, int vectorCapacity) {
    return Math.max(minReduceRows(vectorCapacity), k > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : 2 * k);
  }

  /** The smallest reduction threshold at {@code vectorCapacity}: five vectors of rows. */
  public static long minReduceRows(int vectorCapacity) {
    return (long) MIN_REDUCE_VECTORS * vectorCapacity;
  }

  /**
   * Whether a top-k with bound {@code k} spills: {@code 2k} passes {@link #minReduceRows}, so its
   * state is not bounded by the smallest reduction threshold.
   */
  public static boolean topKSpills(long k, int vectorCapacity) {
    return k > minReduceRows(vectorCapacity) / 2;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new Runs(
        id,
        context,
        spills(context.vectorCapacity()) ? OperatorSpill.of(context, id, "sort") : null);
  }

  /** A full sort spills its runs, and so does a top-k whose bound {@link #topKSpills}. */
  @Override
  public boolean spillable(ExecutionOptions options) {
    return spills(options.vectorCapacity());
  }

  private boolean spills(int vectorCapacity) {
    return type == PhysicalOperatorType.ORDER_BY || topKSpills(bound, vectorCapacity);
  }

  /** The rows of one block of a sealed run: four vectors. */
  static int blockRows(int vectorCapacity) {
    return 4 * vectorCapacity;
  }

  /** The sorted runs the workers published, by worker index. */
  static final class Runs implements OperatorSharedState {

    private final int operatorId;
    private final ExecutionContext context;
    private final AtomicReferenceArray<SortRun> runs;
    // The sort's spill state; null when the execution spills nothing or for a top-k that keeps
    // its state in memory. With it, the workers' sealed runs live in its consumers instead of being
    // published here.
    final OperatorSpill spill;
    private boolean finalized;

    Runs(int operatorId, ExecutionContext context, OperatorSpill spill) {
      this.operatorId = operatorId;
      this.context = context;
      this.runs = new AtomicReferenceArray<>(context.workerSlots());
      this.spill = spill;
    }

    ExecutionContext context() {
      return context;
    }

    /** The finished workers' sorted runs move to one archive consumer. */
    @Override
    public void passEnded() {
      if (spill != null) {
        spill.archiveFinished();
      }
    }

    void publish(int workerIndex, SortRun run) {
      if (finalized || !runs.compareAndSet(workerIndex, null, run)) {
        throw new IllegalStateException(
            "worker " + workerIndex + " published twice into order-by " + operatorId);
      }
    }

    @Override
    public void finalizeState() {
      if (finalized) {
        throw new IllegalStateException("order-by " + operatorId + " finalized twice");
      }
      finalized = true;
      long published = 0;
      for (int w = 0; w < runs.length(); w++) {
        if (runs.get(w) != null) {
          published++;
        }
      }
      context.profile().add(QueryProfile.Metric.ORDER_BY_RUNS, operatorId, published);
    }

    /**
     * The worker indexes of the non-empty published runs, in worker order; empty runs are closed.
     * The runs stay owned by this state, which closes any the scan did not {@link #release}.
     */
    int[] nonEmpty() {
      int count = 0;
      for (int w = 0; w < runs.length(); w++) {
        SortRun run = runs.get(w);
        if (run != null && run.rows() > 0) {
          count++;
        } else {
          release(w);
        }
      }
      int[] indexes = new int[count];
      int next = 0;
      for (int w = 0; w < runs.length(); w++) {
        if (runs.get(w) != null) {
          indexes[next++] = w;
        }
      }
      return indexes;
    }

    /** The run worker {@code workerIndex} published. */
    SortRun run(int workerIndex) {
      return runs.get(workerIndex);
    }

    /** Closes worker {@code workerIndex}'s run, once, whoever releases it first. */
    void release(int workerIndex) {
      SortRun run = runs.getAndSet(workerIndex, null);
      if (run != null) {
        run.close();
      }
    }

    @Override
    public void close() {
      // Spilled and pinned runs are dropped first, waiting for a spill in progress.
      RuntimeException failure = spill == null ? null : spill.dropAll(context.profile(), null);
      for (int w = 0; w < runs.length(); w++) {
        failure = Cleanup.close(runs.getAndSet(w, null), failure);
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    return new LocalState(worker, input);
  }

  @Override
  public String describe() {
    String description = "Order By: " + keyText + ", Expressions: " + payloadText;
    if (type != PhysicalOperatorType.TOP_K) {
      return description;
    }
    description += ", Skip: " + skip + ", Limit: " + limit;
    return generatedStage ? description + " generatedStage" : description;
  }

  /**
   * Whether code generation may build the top-k stage for this sink (rule {@code GeneratedTopK}).
   */
  public boolean generatedStage() {
    return generatedStage;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  private final class LocalState implements Sink, TopKBoundary {

    private final WorkerContext worker;
    private final OperatorLocalState input;
    private final OperatorProfile profile;
    private final Runs runs;
    private final Runnable cancellation;

    private final DataChunk[] scopeChunks;
    private final DataChunk rowChunk;

    /** Whether the first key's values are pre-filtered against the boundary before encoding. */
    private final boolean prefilterFirstKey;

    private final DataChunk[] flatChunks;
    private final int[] flatChunkPositions;
    private final int[][] positions;

    private final DataChunk[] keyChunks;
    private final int[] keySlots;
    private final int[] keyChunkPositions;
    private final VectorView[] keyViews;

    /** Each key's row positions for a generated encode; reused every batch. */
    private final int[][] keyRows;

    private final OperatorStageTap tap;

    private final DataChunk[] payloadChunks;
    private final int[] payloadSlots;
    private final int[] payloadChunkOf;
    private final VectorView[] payloadViews;

    private final DataChunk[] listChunks;
    private final int[][] listSlots;
    private final VectorView[][] listViews;
    private final int[][] listChunkOf;
    private final int[][][] listPositions;
    private final int[] listCounts;

    private final long threshold;
    // Allocated at the first compaction; only a bounded sort that compacts needs it.
    private long[] compactScratch = HeapScratch.emptyLongs();
    private final int rowCapacity;
    private SortRun run;
    // The worker's spillable consumer while a spilling sort runs; else null.
    private SortConsumer consumer;
    private int runCount;
    private long boundary = -1;
    private long peakBytes;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      this.worker = worker;
      this.input = input;
      this.profile = worker.profile();
      this.runs = (Runs) worker.execution().sharedState(id);
      this.cancellation = () -> worker.checkCancelled(id);
      int chunkCount = worker.chunks().size();
      this.scopeChunks = new DataChunk[inputScope.length];
      for (int i = 0; i < inputScope.length; i++) {
        scopeChunks[i] = worker.chunk(inputScope[i]);
      }
      this.rowChunk = columns.rowChunk() >= 0 ? worker.chunk(columns.rowChunk()) : null;
      int capacity = rowChunk == null ? 1 : rowChunk.capacity();
      this.positions = new int[chunkCount][];
      int flat = 0;
      for (DataPos payload : columns.payloads()) {
        int chunk = payload.chunkPosition();
        if (chunk != columns.rowChunk() && positions[chunk] == null) {
          positions[chunk] = new int[1];
          flat++;
        }
      }
      this.rowCapacity = capacity;
      if (rowChunk != null) {
        positions[columns.rowChunk()] = HeapScratch.emptyInts();
      }
      this.flatChunks = new DataChunk[flat];
      this.flatChunkPositions = new int[flat];
      int f = 0;
      for (int chunk = 0; chunk < chunkCount; chunk++) {
        if (positions[chunk] != null && chunk != columns.rowChunk()) {
          flatChunks[f] = worker.chunk(chunk);
          flatChunkPositions[f++] = chunk;
        }
      }
      this.keyChunks = new DataChunk[keyPositions.size()];
      this.keySlots = new int[keyPositions.size()];
      this.keyChunkPositions = new int[keyPositions.size()];
      for (int k = 0; k < keyChunks.length; k++) {
        keyChunkPositions[k] = keyPositions.get(k).chunkPosition();
        keyChunks[k] = worker.chunk(keyChunkPositions[k]);
        keySlots[k] = keyPositions.get(k).vectorPosition();
        if (positions[keyChunkPositions[k]] == null) {
          throw new IllegalStateException("order-by " + id + ": key " + k + " is not a payload");
        }
      }
      this.keyViews = new VectorView[keyChunks.length];
      List<DataPos> payloads = columns.payloads();
      this.payloadChunks = new DataChunk[payloads.size()];
      this.payloadSlots = new int[payloads.size()];
      this.payloadChunkOf = new int[payloads.size()];
      for (int c = 0; c < payloadChunks.length; c++) {
        payloadChunkOf[c] = payloads.get(c).chunkPosition();
        payloadChunks[c] = worker.chunk(payloadChunkOf[c]);
        payloadSlots[c] = payloads.get(c).vectorPosition();
      }
      this.payloadViews = new VectorView[payloads.size()];
      List<List<DataPos>> lists = columns.lists();
      this.listChunks = new DataChunk[lists.size()];
      this.listSlots = new int[lists.size()][];
      this.listViews = new VectorView[lists.size()][];
      this.listChunkOf = new int[lists.size()][];
      this.listPositions = new int[lists.size()][][];
      this.listCounts = new int[lists.size()];
      for (int g = 0; g < listChunks.length; g++) {
        List<DataPos> group = lists.get(g);
        listChunks[g] = worker.chunk(group.getFirst().chunkPosition());
        listSlots[g] = new int[group.size()];
        for (int c = 0; c < group.size(); c++) {
          listSlots[g][c] = group.get(c).vectorPosition();
        }
        listViews[g] = new VectorView[group.size()];
        listChunkOf[g] = new int[group.size()];
        listPositions[g] = new int[][] {HeapScratch.emptyInts()};
      }
      this.threshold =
          bound >= 0 ? reduceThreshold(bound, worker.vectorCapacity()) : Long.MAX_VALUE;
      this.prefilterFirstKey = prefiltersFirstKey();
      this.keyRows = new int[keyChunks.length][];
      this.tap = new OperatorStageTap(worker, id);
      if (runs.spill != null) {
        SortConsumer spilling = new SortConsumer();
        runs.spill.register(spilling);
        consumer = spilling;
      }
      if (bound >= 0 && keys.firstKeyPrefilters()) {
        worker.registerTopKBoundary(this);
      }
    }

    @Override
    public int keepWithinBoundary(VectorView firstKey, int[] positions, int count) {
      if (boundary < 0) {
        return count;
      }
      return keys.keepFirstKeysAtMost(firstKey, positions, count, run.records(), boundary);
    }

    /**
     * The worker's sort state as a spillable consumer: its open run is the current {@link SortRun};
     * a seal sorts it and copies it, or a top-k's first {@code k} rows of it, into sorted blocks, a
     * {@link SortedRun}. Its open bytes and growth are computed on the owning thread and cached for
     * others.
     */
    private final class SortConsumer extends SpillableConsumer {

      private final SortedRun.Home home;
      private volatile Thread owner = Thread.currentThread();
      private volatile long cachedOpenBytes;
      private volatile long cachedGrowthBytes;

      SortConsumer() {
        super("order-by #" + id + " worker " + worker.workerIndex());
        this.home =
            new SortedRun.Home(
                runs.spill,
                runs.spill.label(worker.workerIndex(), 0),
                keys,
                columns.payloadLayouts(),
                columns.listLayouts(),
                worker.vectorCapacity());
        home.owner = owner;
      }

      @Override
      public long bytes() {
        return openBytes() + home.residentBytes.get();
      }

      @Override
      public long openBytes() {
        if (Thread.currentThread() != owner) {
          return cachedOpenBytes;
        }
        long bytes = run == null ? 0 : run.allocatedBytes();
        cachedOpenBytes = bytes;
        return bytes;
      }

      @Override
      public long batchGrowthBytes() {
        if (Thread.currentThread() != owner) {
          return cachedGrowthBytes;
        }
        long perRow = keys.recordBytes() + Long.BYTES;
        long growth;
        if (run == null || run.rows() == 0) {
          growth = (long) worker.vectorCapacity() * (perRow + 64);
        } else if (run.rows() + rowCapacity > run.capacity()) {
          // The next batch doubles every column: the new buffers come before the old ones go.
          growth = 2 * run.allocatedBytes();
        } else {
          // String bytes and nested children double on their own.
          long payloadPerRow = run.payloads.allocatedBytes() / run.rows() + 1;
          growth = 2 * rowCapacity * payloadPerRow;
        }
        cachedGrowthBytes = growth;
        return growth;
      }

      @Override
      protected void seal() {
        if (run == null || run.rows() == 0) {
          return;
        }
        run.sort(cancellation);
        SortRun sealed = run;
        long kept = bound >= 0 ? bound : Long.MAX_VALUE;
        java.util.List<SortRun> blocks =
            sealed.compactBlocks(
                kept,
                blockRows(worker.vectorCapacity()),
                LocalState.this::freshScope,
                compactScratch());
        if (sealed.rows() > kept) {
          profile.add(QueryProfile.Metric.TOP_K_REDUCTIONS, id, 1);
        }
        boundary = -1;
        run = null;
        cachedOpenBytes = 0;
        sealed.close();
        addRun(new SortedRun(home, blocks));
        profile.add(QueryProfile.Metric.ORDER_BY_RUNS, id, 1);
      }

      /** Seals the rest at the worker's combine and leaves the consumer without an owner. */
      void finishSink() {
        seal();
        owner = null;
        home.owner = null;
        cachedOpenBytes = 0;
        cachedGrowthBytes = 0;
        ownedBy(null);
      }
    }

    private long[] compactScratch() {
      if (compactScratch.length == 0) {
        compactScratch = new long[worker.vectorCapacity()];
      }
      return compactScratch;
    }

    @Override
    public void execute() {
      long start = System.nanoTime();
      try {
        while (input.getNextTuple()) {
          worker.checkCancelled(id);
          profile.add(QueryProfile.Metric.BATCHES, id, 1);
          if (bound == 0) {
            break;
          }
          TopKStage stage = (TopKStage) tap.stage();
          long started = tap.start();
          consume(stage);
          tap.end(started);
          if (run != null) {
            if (run.rows() > threshold) {
              reduce();
            }
            peakBytes = Math.max(peakBytes, run.allocatedBytes());
          }
        }
      } catch (QueryExecutionException failure) {
        throw failure;
      } catch (RuntimeException failure) {
        throw QueryExecutionException.failed(failure, id, worker.pipeline().id());
      } finally {
        profile.add(QueryProfile.Metric.TIME_NANOS, id, System.nanoTime() - start);
      }
    }

    /** One batch; {@code stage} pre-filters and encodes when bound, else the interpreted path. */
    private void consume(TopKStage stage) {
      if (consumer != null) {
        consumer.checkGrant();
      }
      for (DataChunk chunk : scopeChunks) {
        if (chunk.state().selection().selectedCount() == 0) {
          return;
        }
      }
      long weight = worker.resultSet().multiplicity();
      int count;
      if (rowChunk == null) {
        count = 1;
      } else {
        SelectionVector selection = rowChunk.state().selection();
        int[] rows =
            HeapScratch.ensure(
                positions[columns.rowChunk()], (int) selection.selectedCount(), rowCapacity);
        positions[columns.rowChunk()] = rows;
        count = SelectionCursor.fillPositions(selection, rows);
      }
      for (int f = 0; f < flatChunks.length; f++) {
        positions[flatChunkPositions[f]][0] = flatChunks[f].state().selection().lastPosition();
      }
      long tuples = (long) count;
      for (int g = 0; g < listChunks.length; g++) {
        SelectionVector listSelection = listChunks[g].state().selection();
        int[] tuplePositions =
            HeapScratch.ensure(
                listPositions[g][0], (int) listSelection.selectedCount(), listChunks[g].capacity());
        listPositions[g][0] = tuplePositions;
        int selected = SelectionCursor.fillPositions(listSelection, tuplePositions);
        listCounts[g] = selected;
        tuples = saturatingMultiply(tuples, selected);
      }
      profile.add(QueryProfile.Metric.ORDER_BY_INPUT_ROWS, id, saturatingMultiply(tuples, weight));
      if (stage != null) {
        tap.generated(count);
      }
      if (run == null) {
        run = openRun();
      }
      if (boundary >= 0 && prefilterFirstKey) {
        // Rows ordering strictly after the boundary on the first key are dropped before any key
        // is encoded; the record filter below still decides the ties.
        keyViews[0] = keyChunks[0].vector(keySlots[0]).view();
        int[] rows = positions[columns.rowChunk()];
        int kept =
            stage != null
                ? stage.keepFirstKeysAtMost(
                    keyViews[0],
                    rows,
                    count,
                    run.records(),
                    boundary * keys.recordBytes() + keys.offset(0))
                : keys.keepFirstKeysAtMost(keyViews[0], rows, count, run.records(), boundary);
        profile.add(QueryProfile.Metric.TOP_K_BOUNDARY_REJECTED, id, count - kept);
        count = kept;
        if (count == 0) {
          return;
        }
      }
      long first = run.rows();
      MemorySegment records = run.reserve(count);
      for (int k = 0; k < keyViews.length; k++) {
        keyViews[k] = keyChunks[k].vector(keySlots[k]).view();
        keyRows[k] = positions[keyChunkPositions[k]];
      }
      if (stage != null) {
        stage.encode(keyViews, keyRows, count, records, first);
      } else {
        for (int k = 0; k < keyViews.length; k++) {
          keys.encode(k, keyViews[k], keyRows[k], count, records, first);
        }
      }
      if (boundary >= 0) {
        count = filter(records, first, count);
        if (count == 0) {
          return;
        }
      }
      for (int c = 0; c < payloadViews.length; c++) {
        payloadViews[c] = payloadChunks[c].vector(payloadSlots[c]).view();
      }
      run.payloads.append(payloadViews, payloadChunkOf, positions, count);
      for (int g = 0; g < listChunks.length; g++) {
        VectorView[] views = listViews[g];
        for (int c = 0; c < views.length; c++) {
          views[c] = listChunks[g].vector(listSlots[g][c]).view();
        }
        run.lists[g].append(views, listChunkOf[g], listPositions[g], listCounts[g]);
      }
      run.commit(count, weight);
      profile.add(QueryProfile.Metric.ORDER_BY_ROWS_STORED, id, count);
    }

    private static long saturatingMultiply(long a, long b) {
      long product = a * b;
      return Math.multiplyHigh(a, b) != 0 || product < 0 ? Long.MAX_VALUE : product;
    }

    /**
     * Keeps the encoded records of {@code [first, first + count)} that order before the boundary,
     * compacting them and their row positions in place; returns how many were kept.
     */
    private int filter(MemorySegment records, long first, int count) {
      int kept = 0;
      int[] rows = rowChunk == null ? null : positions[columns.rowChunk()];
      long stride = keys.recordBytes();
      for (int i = 0; i < count; i++) {
        long record = first + i;
        if (keys.compareUnstored(
                records, record, keyViews, positions, keyChunkPositions, i, boundary, run.payloads)
            >= 0) {
          continue;
        }
        if (kept != i) {
          MemorySegment.copy(
              records, record * stride, records, (first + kept) * stride, keys.keyBytes());
          rows[kept] = rows[i];
        }
        kept++;
      }
      profile.add(QueryProfile.Metric.TOP_K_BOUNDARY_REJECTED, id, count - kept);
      return kept;
    }

    private SortRun openRun() {
      return new SortRun(
          keys,
          columns.payloadLayouts(),
          columns.listLayouts(),
          worker.governor(),
          freshScope(),
          worker.vectorCapacity());
    }

    /** Sorts the run and keeps its first {@code bound} rows in a fresh run; sets the boundary. */
    private void reduce() {
      run.sort(cancellation);
      SortRun fresh = run.compact(bound, freshScope(), compactScratch());
      SortRun old = run;
      run = fresh;
      old.close();
      boundary = run.rows() == bound ? bound - 1 : -1;
      profile.add(QueryProfile.Metric.TOP_K_REDUCTIONS, id, 1);
    }

    private MemoryScope freshScope() {
      MemoryScope scope =
          worker
              .execution()
              .queryScope()
              .createChild(
                  "order-by-" + id + "-worker-" + worker.workerIndex() + "-run-" + runCount++,
                  ScopeRole.SINK);
      if (consumer != null) {
        scope.markSpillable();
      }
      return scope;
    }

    @Override
    public void combine() {
      try {
        if (consumer != null) {
          // Every row becomes a sealed run that the result scan merges.
          if (run != null) {
            peakBytes = Math.max(peakBytes, run.allocatedBytes());
          }
          consumer.finishSink();
          consumer = null;
        } else if (run != null) {
          run.sort(cancellation);
          if (bound >= 0 && run.rows() > bound) {
            SortRun fresh = run.compact(bound, freshScope(), compactScratch());
            SortRun old = run;
            run = fresh;
            old.close();
            profile.add(QueryProfile.Metric.TOP_K_REDUCTIONS, id, 1);
          }
          run.releaseScratch();
          peakBytes = Math.max(peakBytes, run.allocatedBytes());
          SortRun published = run;
          run = null;
          runs.publish(worker.workerIndex(), published);
        }
        profile.add(QueryProfile.Metric.ORDER_BY_STATE_BYTES, id, peakBytes);
      } catch (QueryExecutionException failure) {
        throw failure;
      } catch (RuntimeException failure) {
        throw QueryExecutionException.failed(failure, id, worker.pipeline().id());
      }
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      if (consumer != null) {
        // The sink did not combine: its sealed runs are dropped before its open run closes.
        SortConsumer open = consumer;
        consumer = null;
        failure = runs.spill.drop(open, null);
      }
      SortRun open = run;
      run = null;
      failure = Cleanup.close(open, failure);
      failure = Cleanup.close(tap, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
