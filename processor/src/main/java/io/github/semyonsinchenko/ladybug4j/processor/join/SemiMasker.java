package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.ProcessorContracts;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.SelectionEdits;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The semi masker of sideways information passing: native {@code SingleTableSemiMasker} and {@code
 * MultiTableSemiMasker} ({@code src/processor/operator/semi_masker.cpp}) for node keys. It passes
 * every batch through unchanged and marks the offset of each selected, non-null key in its worker's
 * mask of the key's node table; keys of other tables are ignored. The shared state merges the
 * worker masks by union at finalize and enables the merged masks. Its targets, node scans and
 * extensions resolved from the plan, read the merged masks only in pipelines that depend on this
 * operator's pipeline.
 *
 * <p>With node-ID-list keys (native {@code NodeIDsSingleTableSemiMasker} and {@code
 * NodeIDsMultipleTableSemiMasker}), the key is a list of internal IDs, the intermediate nodes of a
 * path-tracking recursive extend's rows, and each selected row also marks its two endpoint IDs.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); worker masks are worker-local until
 * merged; the merged masks live in the execution's shared state until it closes.
 */
public final class SemiMasker implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final String keyName;
  private final DataPos key;
  private final DataPos firstEndpoint;
  private final DataPos secondEndpoint;
  private final long[] tableIds;
  private final long[] cardinalities;
  private final List<Integer> targetIds;
  private final String direction;
  private final SemiMaskTargetType targetType;
  private final int[] outputScope;
  private final int hash;

  public SemiMasker(
      int id,
      PhysicalOperator child,
      String keyName,
      DataPos key,
      long[] tableIds,
      long[] cardinalities,
      List<Integer> targetIds,
      String direction,
      SemiMaskTargetType targetType,
      int[] outputScope) {
    this(
        id,
        child,
        keyName,
        key,
        null,
        null,
        tableIds,
        cardinalities,
        targetIds,
        direction,
        targetType,
        outputScope);
  }

  private SemiMasker(
      int id,
      PhysicalOperator child,
      String keyName,
      DataPos key,
      DataPos firstEndpoint,
      DataPos secondEndpoint,
      long[] tableIds,
      long[] cardinalities,
      List<Integer> targetIds,
      String direction,
      SemiMaskTargetType targetType,
      int[] outputScope) {
    this.id = id;
    this.child = child;
    this.keyName = keyName;
    this.key = key;
    this.firstEndpoint = firstEndpoint;
    this.secondEndpoint = secondEndpoint;
    this.tableIds = tableIds.clone();
    this.cardinalities = cardinalities.clone();
    this.targetIds = List.copyOf(targetIds);
    this.direction = direction;
    this.targetType = targetType;
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.SEMI_MASKER.stableCode();
  }

  /**
   * A node-ID-list masker of {@code SCAN_NODE} targets: each selected row marks every entry of its
   * {@code list} of internal IDs and its {@code first} and {@code second} endpoint IDs. The list,
   * the endpoints and the selection share one chunk.
   */
  public static SemiMasker nodeIdList(
      int id,
      PhysicalOperator child,
      String keyName,
      DataPos list,
      DataPos first,
      DataPos second,
      long[] tableIds,
      long[] cardinalities,
      List<Integer> targetIds,
      String direction,
      int[] outputScope) {
    if (first.chunkPosition() != list.chunkPosition()
        || second.chunkPosition() != list.chunkPosition()) {
      throw new IllegalArgumentException("node-ID-list key and endpoints must share one chunk");
    }
    return new SemiMasker(
        id,
        child,
        keyName,
        list,
        first,
        second,
        tableIds,
        cardinalities,
        targetIds,
        direction,
        SemiMaskTargetType.SCAN_NODE,
        outputScope);
  }

  /**
   * The stable unsupported-feature failure of a semi masker that cannot be mapped, with {@code
   * detail} naming the masker.
   */
  public static UnsupportedFeatureException reject(String detail) {
    return Placeholder.fail(ProcessorContracts.SEMI_MASKER, detail);
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.SEMI_MASKER;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  /** The operator IDs of the scans and extensions reading this masker's masks. */
  public List<Integer> targetIds() {
    return targetIds;
  }

  /** The native target kind of this masker. */
  public SemiMaskTargetType targetType() {
    return targetType;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new Masks(id, context, tableIds, cardinalities, targetType);
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    Masks masks = (Masks) worker.execution().sharedState(id);
    DataChunk keyChunk = worker.chunk(key.chunkPosition());
    ValueVector keyVector = keyChunk.vector(key.vectorPosition());
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    SemiMask[] local = masks.register();
    SelectionCursor cursor = new SelectionCursor();
    if (firstEndpoint != null) {
      ValueVector first = keyChunk.vector(firstEndpoint.vectorPosition());
      ValueVector second = keyChunk.vector(secondEndpoint.vectorPosition());
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          if (!input.getNextTuple()) {
            return false;
          }
          cursor.reset(keyChunk.state().selection());
          long selected = markLists(cursor, keyVector.view(), first.view(), second.view(), local);
          profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, selected);
          profile.add(
              QueryProfile.Metric.OUTPUT_ROWS,
              operatorId,
              SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
          return true;
        }
      };
    }
    return new StreamingState(id, worker) {
      @Override
      public boolean next() {
        if (!input.getNextTuple()) {
          return false;
        }
        VectorView keys = keyVector.view();
        boolean nullable = keys.mayHaveNulls();
        cursor.reset(keyChunk.state().selection());
        long selected = 0;
        for (int position = cursor.next(); position >= 0; position = cursor.next()) {
          selected++;
          if (nullable && !keys.isValid(position)) {
            continue;
          }
          long tableId = keys.tableIdAt(position);
          for (int t = 0; t < tableIds.length; t++) {
            if (tableIds[t] == tableId) {
              local[t].mask(keys.offsetAt(position));
              break;
            }
          }
        }
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, selected);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
        return true;
      }
    };
  }

  /**
   * Marks, for each selected row, its two endpoint IDs and every ID of its list; returns the number
   * of selected rows. A null list or endpoint marks nothing.
   */
  private long markLists(
      SelectionCursor cursor,
      VectorView lists,
      VectorView first,
      VectorView second,
      SemiMask[] local) {
    VectorView ids = lists.child(0);
    boolean nullableLists = lists.mayHaveNulls();
    boolean nullableIds = ids.mayHaveNulls();
    long selected = 0;
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      selected++;
      markId(first, position, local);
      markId(second, position, local);
      if (nullableLists && !lists.isValid(position)) {
        continue;
      }
      int end = lists.listEnd(position);
      for (int entry = lists.listStart(position); entry < end; entry++) {
        if (!nullableIds || ids.isValid(entry)) {
          markOffset(ids.tableIdAt(entry), ids.offsetAt(entry), local);
        }
      }
    }
    return selected;
  }

  private void markId(VectorView view, int position, SemiMask[] local) {
    if (view.isValid(position)) {
      markOffset(view.tableIdAt(position), view.offsetAt(position), local);
    }
  }

  private void markOffset(long tableId, long offset, SemiMask[] local) {
    for (int t = 0; t < tableIds.length; t++) {
      if (tableIds[t] == tableId) {
        local[t].mask(offset);
        return;
      }
    }
  }

  @Override
  public String describe() {
    return (firstEndpoint == null ? "" : "nodeIdList ")
        + "key="
        + keyName
        + " at "
        + key.chunkPosition()
        + ":"
        + key.vectorPosition()
        + " tables="
        + Arrays.toString(tableIds)
        + " targets="
        + targetIds
        + " targetType="
        + targetType
        + " sip="
        + direction;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  /**
   * The masks of one execution: every worker's local masks, then, after finalize, one merged and
   * enabled mask per node table. Mask words are governed off-heap scratch in the query scope,
   * closed when they are dropped.
   */
  public static final class Masks implements OperatorSharedState {

    private final int operatorId;
    private final ExecutionContext context;
    private final MemoryGovernor governor;
    private final long[] tableIds;
    private final long[] cardinalities;
    private final SemiMaskTargetType targetType;
    private final List<SemiMask[]> locals = new ArrayList<>();
    private SemiMask[] merged;
    private boolean closed;

    public Masks(
        int operatorId,
        ExecutionContext context,
        long[] tableIds,
        long[] cardinalities,
        SemiMaskTargetType targetType) {
      this.operatorId = operatorId;
      this.context = context;
      this.governor = context.governor();
      this.tableIds = tableIds;
      this.cardinalities = cardinalities;
      this.targetType = targetType;
    }

    /** The native target kind of the masker that created this state. */
    public SemiMaskTargetType targetType() {
      return targetType;
    }

    /** Creates and registers one worker's local masks, one per node table. */
    public synchronized SemiMask[] register() {
      SemiMask[] masks = allocate();
      locals.add(masks);
      return masks;
    }

    private SemiMask[] allocate() {
      SemiMask[] masks = new SemiMask[tableIds.length];
      try {
        for (int t = 0; t < masks.length; t++) {
          masks[t] = allocate(Math.max(cardinalities[t] - 1, 0));
        }
      } catch (RuntimeException | Error failure) {
        for (SemiMask mask : masks) {
          if (mask != null) {
            mask.close();
          }
        }
        throw failure;
      }
      return masks;
    }

    private SemiMask allocate(long maxOffset) {
      return SemiMask.create(maxOffset, governor, context.queryScope());
    }

    /** Native {@code mergeToGlobal}: the union of every worker's masks, then enabled. */
    @Override
    public synchronized void finalizeState() {
      if (merged != null) {
        throw new IllegalStateException("semi masker " + operatorId + " finalized twice");
      }
      // One worker's masks are the union already: adopt them instead of copying.
      boolean adopt = locals.size() == 1;
      SemiMask[] result = adopt ? locals.getFirst() : allocate();
      long set = 0;
      long domain = 0;
      for (int t = 0; t < result.length; t++) {
        if (!adopt) {
          for (SemiMask[] local : locals) {
            result[t].union(local[t]);
          }
        }
        result[t].enable();
        set += result[t].getNumMaskedNodes();
        domain += cardinalities[t];
      }
      if (!adopt) {
        for (SemiMask[] local : locals) {
          for (SemiMask mask : local) {
            release(mask);
          }
        }
      }
      locals.clear();
      merged = result;
      context.profile().add(QueryProfile.Metric.MASK_SET_OFFSETS, operatorId, set);
      context.profile().add(QueryProfile.Metric.MASK_DOMAIN, operatorId, domain);
    }

    private void release(SemiMask mask) {
      mask.close();
    }

    /**
     * The merged mask of node table {@code tableId}, or null when this masker names no such table.
     *
     * @throws IllegalStateException if the masks were not merged yet: a target pipeline started
     *     before this masker's pipeline was finalized
     */
    public synchronized SemiMask merged(long tableId) {
      if (merged == null) {
        throw new IllegalStateException(
            "the masks of semi masker " + operatorId + " were read before they were merged");
      }
      for (int t = 0; t < tableIds.length; t++) {
        if (tableIds[t] == tableId) {
          return merged[t];
        }
      }
      return null;
    }

    @Override
    public synchronized void close() {
      if (closed) {
        return;
      }
      closed = true;
      RuntimeException failure = null;
      for (SemiMask[] local : locals) {
        for (SemiMask mask : local) {
          failure = Cleanup.close(mask, failure);
        }
      }
      if (merged != null) {
        for (SemiMask mask : merged) {
          failure = Cleanup.close(mask, failure);
        }
      }
      locals.clear();
      merged = null;
      if (failure != null) {
        throw failure;
      }
    }
  }
}
