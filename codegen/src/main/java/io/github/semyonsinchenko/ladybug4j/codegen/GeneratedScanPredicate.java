package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import io.github.semyonsinchenko.ladybug4j.processor.ScanPredicateStage;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * One worker's generated kernel of one owned predicate stage of an extend (change 135.16, the
 * reverted step 3 of change 135.2 restored as an experiment): the compiled single-filter region of
 * {@code ScanRelTable.predicateStages}, run over the extend's scan chunk while the storage scan
 * filters a decoded window. The frame binding follows {@link GeneratedRegionState}: the stage's one
 * domain is the scan chunk with rows {@code [0, count)} selected, and the kept rows are read back
 * from the domain's mask; no selection is published, as the scan compacts the kept rows itself.
 *
 * <p>Errors follow the deferred first-error protocol of the region: a stage whose conjunct may
 * raise reports the row reference's failing node and row, which this kernel throws as the {@link
 * ExpressionEvaluationException} the interpreted evaluator throws over the same rows.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); it owns its scratch lease and releases it
 * exactly once in {@link #close}. The compiled stage is shared plan state.
 */
final class GeneratedScanPredicate implements ScanPredicateStage {

  private final GeneratedRegionStage plan;
  private final StageIR ir;
  private final CompiledStage stage;
  private final StageFrame frame;
  private final int[] vectorPositions;
  private final int capacity;

  private final MemoryOwner scratchOwner;
  private final BufferLease scratchLease;
  private boolean closed;

  /** The factory a statement binds for one compiled predicate stage. */
  static ScanPredicateStage.Factory factory(GeneratedRegionStage plan) {
    return worker -> new GeneratedScanPredicate(plan, worker);
  }

  private GeneratedScanPredicate(GeneratedRegionStage plan, WorkerContext worker) {
    this.plan = plan;
    this.ir = plan.ir;
    if (ir.domains().size() != 1 || !ir.writes().isEmpty()) {
      throw new IllegalStateException(
          "a predicate stage has one domain and no output, got "
              + ir.domains().size()
              + " domains and "
              + ir.writes().size()
              + " outputs");
    }
    List<Object> slotValues = plan.slotValues(worker.parameters());
    this.stage = plan.stageFor(slotValues);
    int columns = ir.columns().size();
    vectorPositions = new int[columns];
    int domain = ir.domains().getFirst();
    for (int i = 0; i < columns; i++) {
      StageIR.Column column = ir.columns().get(i);
      if (column.encoding() == StageIR.Encoding.FLAT
          || column.position().chunkPosition() != domain) {
        throw new IllegalStateException("a predicate stage reads only the scan's own rows");
      }
      vectorPositions[i] = column.position().vectorPosition();
    }
    capacity = Math.max(64, worker.chunk(domain).capacity());
    frame =
        new StageFrame(
            columns,
            1,
            (capacity + 63) >>> 6,
            plan.partition.scratch().size(),
            0,
            plan.partition.batch().size(),
            ir.region().steps().size(),
            plan.fallibleNodes.length,
            ir.slots().size());
    MemoryOwner owner = null;
    BufferLease lease = null;
    try {
      long words = (long) ((capacity + 63) >>> 6) << 3;
      long scratchBytes = 0;
      for (int node : plan.partition.scratch()) {
        long values = valueBytes(ir.nodes().get(node), capacity, words);
        scratchBytes = MemorySizes.checkedAdd(scratchBytes, MemorySizes.checkedAdd(values, words));
      }
      long columnBytes = scratchBytes;
      boolean anyText = false;
      for (Object value : slotValues) {
        if (value instanceof Utf8Constant text) {
          scratchBytes = MemorySizes.checkedAdd(scratchBytes, text.length());
          anyText = true;
        }
      }
      if (scratchBytes > 0 || anyText) {
        ScratchBuffers.Allocation scratch =
            ScratchBuffers.allocate(Math.max(1, scratchBytes), worker.governor(), worker.scope());
        owner = scratch.owner();
        lease = scratch.lease();
        long offset = 0;
        for (int s = 0; s < plan.partition.scratch().size(); s++) {
          StageIR.Node node = ir.nodes().get(plan.partition.scratch().get(s));
          long values = valueBytes(node, capacity, words);
          frame.scratchValues[s] = lease.segment().asSlice(offset, values);
          offset += values;
          frame.scratchValidity[s] = lease.segment().asSlice(offset, words);
          offset += words;
        }
        offset = columnBytes;
        for (int slot = 0; slot < slotValues.size(); slot++) {
          if (slotValues.get(slot) instanceof Utf8Constant text) {
            MemorySegment copy = lease.segment().asSlice(offset, text.length());
            copy.copyFrom(text.bytes());
            frame.utf8[slot] = copy;
            offset += text.length();
          }
        }
      }
    } catch (RuntimeException | Error failure) {
      if (lease != null) {
        lease.close();
      }
      if (owner != null) {
        owner.close();
      }
      throw failure;
    }
    scratchOwner = owner;
    scratchLease = lease;
  }

  private static long valueBytes(StageIR.Node node, int rows, long words) {
    return GeneratedRegionStage.isFixedWidthValue(node.physicalType())
        ? (long) rows * node.physicalType().width()
        : words;
  }

  @Override
  public int filter(DataChunk chunk, int count, int[] kept) {
    if (closed) {
      throw new IllegalStateException("predicate kernel is closed");
    }
    if (count < 0 || count > capacity) {
      throw new IllegalStateException(
          "a window of " + count + " rows exceeds the kernel's " + capacity + " rows");
    }
    // An ALL domain: the stage's first rows run derives its mask words from [start, end) and
    // writes every word back, so the mask is read only after the run.
    frame.end[0] = count;
    frame.allSelected[0] = true;
    frame.start[0] = 0;
    long[] mask = frame.mask[0];
    int words = (count + 63) >>> 6;
    for (int i = 0; i < vectorPositions.length; i++) {
      VectorView view = chunk.vector(vectorPositions[i]).view();
      if (count > view.count()) {
        throw new IllegalStateException(
            "row " + (count - 1) + " is outside the input's " + view.count() + " rows");
      }
      frame.data[i] = view.data();
      frame.validity[i] = view.validity();
      frame.offsets[i] = view.offsets();
      frame.tableIds[i] = view.tableIds();
      frame.idOffsets[i] = view.idOffsets();
      frame.base[i] = view.base();
      frame.mayHaveNulls[i] = view.mayHaveNulls();
    }
    frame.resetResults();
    boolean passed = stage.run(frame);
    if (frame.failedNode >= 0) {
      int failed = frame.failedNode;
      StageIR.Node node = ir.nodes().get(plan.fallibleNodes[failed]);
      int row = frame.errorRow[failed];
      FunctionValueException failure = frame.errorFailure[failed];
      frame.resetErrors();
      throw new ExpressionEvaluationException(node.source(), row, failure);
    }
    if (!passed) {
      return 0;
    }
    int passing = 0;
    for (int w = 0; w < words; w++) {
      long word = mask[w];
      while (word != 0) {
        kept[passing++] = (w << 6) + Long.numberOfTrailingZeros(word);
        word &= word - 1;
      }
    }
    return passing;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      if (scratchLease != null) {
        scratchLease.close();
      }
    } finally {
      if (scratchOwner != null) {
        scratchOwner.close();
      }
      frame.clear();
    }
  }
}
