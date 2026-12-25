package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.processor.join.BoundedJobJoin;
import io.github.semyonsinchenko.ladybug4j.processor.result.RetainedChunks;
import io.github.semyonsinchenko.ladybug4j.processor.sort.TopKBoundary;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The state of one worker of one task: its {@code WORKER} memory scope, its result set (one chunk
 * per factorization group of the pipeline's descriptor, reused for every batch of the task), its
 * profile counters, its morsel boundary hook, and its pipeline's early-completion cell.
 *
 * <p>Native counterpart: the per-thread {@code ResultSet} and operator copy of {@code
 * ProcessorTask::run} ({@code src/processor/processor_task.cpp}).
 *
 * <p>Lifetime: one worker of one task ({@code WORKER_LOCAL}); single-threaded. The task closes the
 * local operator instances, then the result set, then the scope.
 */
public final class WorkerContext {

  private final ExecutionContext execution;
  private final Pipeline pipeline;
  private final int workerIndex;
  private final MemoryScope scope;
  private final ResultSet resultSet;
  private final List<DataChunk> chunks;
  private final OperatorProfile profile;
  private final MorselTracker morsels;
  private final PipelineCompletion completion;
  // The worker's statement-retained chunk set, or null.
  private RetainedChunks.WorkerChunks retained;
  private BoundedJobJoin coordinator;
  // The fused update the region feeding this pipeline's sink handed over, or null.
  private FusedUpdate fusedUpdate;
  // Per chunk position, the saved run of the flatten that exposes that chunk one position at a
  // time, or null.
  private SavedSelection[] flattenRuns = new SavedSelection[0];
  // Per chunk position, the creation order of its flatten (1, 2, ...), 0 without one.
  private int[] flattenOrders = new int[0];
  private int flattenCount;

  // The top-k sink worker's boundary of this pipeline, when its top-k offers one.
  private TopKBoundary topKBoundary;

  public WorkerContext(
      ExecutionContext execution,
      Pipeline pipeline,
      int workerIndex,
      MemoryScope scope,
      ResultSet resultSet,
      List<DataChunk> chunks,
      OperatorProfile profile) {
    this.execution = execution;
    this.pipeline = pipeline;
    this.workerIndex = workerIndex;
    this.scope = scope;
    this.resultSet = resultSet;
    this.chunks = new ArrayList<>(chunks);
    this.profile = profile;
    this.morsels = MorselTracker.forWorker(execution, pipeline, workerIndex, profile);
    this.completion = execution.completion(pipeline.id());
  }

  /**
   * Marks this worker as run inline by its coordinator, whose {@code join} then watches the query
   * deadline and the coordinator's interrupt at every cancellation check.
   */
  void runInline(BoundedJobJoin join) {
    coordinator = join;
  }

  /**
   * Checks the execution's cancellation flag: once per {@code getNextTuple} and once per morsel. A
   * worker that its coordinator runs inline first lets the coordinator's join check the deadline
   * and the coordinator's interrupt, which nobody else watches during the run.
   *
   * @throws QueryExecutionException with {@link QueryExecutionException#CANCELLED} if set
   */
  public void checkCancelled(int operatorId) {
    profile.add(QueryProfile.Metric.CANCELLATION_CHECKS, operatorId, 1);
    if (coordinator != null) {
      coordinator.checkInline();
    }
    if (execution.isCancelled()) {
      throw QueryExecutionException.cancelled(operatorId, pipeline.id());
    }
  }

  /**
   * Whether the operator at pipeline index {@code pipelineIndex} must stop pulling its input
   * because an operator at that index or above completed the pipeline early: one volatile read,
   * once per {@code getNextTuple} and once per morsel.
   */
  public boolean completedAt(int pipelineIndex) {
    return pipelineIndex <= completion.completedThrough();
  }

  /**
   * Completes this worker's pipeline early at pipeline index {@code pipelineIndex}: every worker
   * stops pulling input at and below it at its next batch or morsel. Returns whether this call
   * raised the completed index, at most once per execution and index.
   */
  public boolean completeAt(int pipelineIndex) {
    return completion.completeThrough(pipelineIndex);
  }

  /** The execution this worker belongs to. */
  /** Attaches the worker's retained chunk set; the worker's build calls it once. */
  void retainChunks(RetainedChunks.WorkerChunks set) {
    this.retained = set;
  }

  /**
   * Chunk {@code ordinal} of operator {@code operatorId}, owned by that operator: the worker's
   * retained chunk for that key, reset, when its set came back from an earlier execution; otherwise
   * a new chunk, reserved under the retained set's governor when the worker has a set, or per
   * execution. The operator releases it with {@link #releaseOwnedChunk}.
   */
  public DataChunk ownedChunk(int operatorId, int ordinal, int capacity) {
    if (retained == null) {
      return DataChunk.create(capacity, governor(), scope());
    }
    long key = RetainedChunks.WorkerChunks.ownedKey(operatorId, ordinal);
    DataChunk chunk = retained.owned.get(key);
    if (chunk != null && retained.reused && chunk.capacity() == capacity && !chunk.isClosed()) {
      return chunk;
    }
    if (chunk != null) {
      chunk.close();
    }
    try {
      chunk = DataChunk.create(capacity, retained.governor, retained.scope);
    } catch (
        io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException denied) {
      // The set holds a chunk of the execution's memory now, so it is not retained.
      chunk = DataChunk.create(capacity, governor(), scope());
    }
    retained.owned.put(key, chunk);
    return chunk;
  }

  /** Releases a chunk of {@link #ownedChunk}: the retained set keeps it, or it closes. */
  public void releaseOwnedChunk(DataChunk chunk) {
    if (chunk == null) {
      return;
    }
    if (retained == null || !retained.owned.containsValue(chunk)) {
      chunk.close();
    }
  }

  public ExecutionContext execution() {
    return execution;
  }

  /** The pipeline this worker runs. */
  /** The vector capacity of this worker's pipeline. */
  public int vectorCapacity() {
    return pipeline.vectorCapacity(execution().vectorCapacity());
  }

  public Pipeline pipeline() {
    return pipeline;
  }

  /** The worker's index within its task, from 0. */
  public int workerIndex() {
    return workerIndex;
  }

  /** The worker's scope; owners registered here are released when the task's worker ends. */
  public ExecutionParameters parameters() {
    return execution.parameters();
  }

  public MemoryScope scope() {
    return scope;
  }

  /** The query governor. */
  public MemoryGovernor governor() {
    return execution.governor();
  }

  /** The execution's storage snapshot token. */
  public ReadSnapshot snapshot() {
    return execution.snapshot();
  }

  /**
   * The worker's result set, reused for every batch of an ordinary task.
   *
   * @throws IllegalStateException for a level slot, whose graph runtime owns its chunks
   */
  public ResultSet resultSet() {
    if (resultSet == null) throw new IllegalStateException("level slots have no result set");
    return resultSet;
  }

  /** The chunk at data-chunk position {@code position}; the stable shell of the whole task. */
  public DataChunk chunk(int position) {
    return chunks.get(position);
  }

  /** The chunks in data-chunk position order, for building expression evaluators. */
  public List<DataChunk> chunks() {
    return List.copyOf(chunks);
  }

  /** The worker-local profile counters. */
  public OperatorProfile profile() {
    return profile;
  }

  /** The morsel boundary hook every source of this worker calls. */
  public MorselTracker morsels() {
    return morsels;
  }

  /**
   * How many morsels this worker claimed. A region state above a source reads it once per batch to
   * tell whether the batch it pulled is the first batch of a new morsel; worker-local.
   */
  public long morselCount() {
    return morsels.morselCount();
  }

  /**
   * Appends an operator-owned chunk at the next data-chunk position: the one-row flat result of a
   * projection computed only from flat inputs, whose vector carries its own single-value state.
   * Returns the assigned position. The result set does not take ownership away from the operator;
   * closing is idempotent on both sides.
   */
  public int appendChunk(DataChunk chunk) {
    resultSet.addChunk(chunk);
    chunks.add(chunk);
    return chunks.size() - 1;
  }

  /**
   * Hands the sink of this worker's pipeline the fused update of the region feeding it (change
   * 136); called by that region's state when it is created, before the sink's state.
   */
  public void bindFusedUpdate(FusedUpdate update) {
    fusedUpdate = update;
  }

  /** The fused update the region feeding this pipeline's sink handed over, or {@code null}. */
  public FusedUpdate fusedUpdate() {
    return fusedUpdate;
  }

  /**
   * Records the saved run of the flatten of chunk {@code chunkPosition}; called by the flatten's
   * state when it is created, after the states below it and before the states above it.
   */
  /** Offers the pipeline's top-k sink boundary to the operators below it in this worker. */
  public void registerTopKBoundary(TopKBoundary boundary) {
    topKBoundary = boundary;
  }

  /** The top-k sink boundary of this pipeline worker, or {@code null} when none was offered. */
  TopKBoundary topKBoundary() {
    return topKBoundary;
  }

  void registerFlattenRun(int chunkPosition, SavedSelection run) {
    if (chunkPosition >= flattenRuns.length) {
      flattenRuns = Arrays.copyOf(flattenRuns, chunkPosition + 1);
      flattenOrders = Arrays.copyOf(flattenOrders, chunkPosition + 1);
    }
    flattenRuns[chunkPosition] = run;
    flattenOrders[chunkPosition] = ++flattenCount;
  }

  /**
   * Of {@code chunkPositions}, the chunk whose flatten was created last, so sits highest and
   * advances fastest: while its run lasts, the other chunks of a flatten below stay on one
   * position. {@code -1} when no chunk has a flatten.
   */
  public int innermostFlattenRun(int[] chunkPositions) {
    int innermost = -1;
    int order = 0;
    for (int chunkPosition : chunkPositions) {
      if (chunkPosition < flattenOrders.length && flattenOrders[chunkPosition] > order) {
        innermost = chunkPosition;
        order = flattenOrders[chunkPosition];
      }
    }
    return innermost;
  }

  /**
   * The saved run of the flatten that exposes chunk {@code chunkPosition} one position at a time,
   * or {@code null}. Its positions are the chunk's positions the operators above see in turn, in
   * order, until {@link SavedSelection#saves()} changes; values at the later positions may still be
   * unwritten, so a reader treats them as hints only.
   */
  public SavedSelection flattenRun(int chunkPosition) {
    return chunkPosition < flattenRuns.length ? flattenRuns[chunkPosition] : null;
  }
}
