package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.OperatorFrame;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues;
import io.github.semyonsinchenko.ladybug4j.processor.TopKStage;
import java.lang.foreign.MemorySegment;

/**
 * One worker's generated top-k stage (change 136): it refreshes its {@link OperatorFrame} from the
 * sink's key views and run records once per batch, after checking that every row it will read lies
 * inside its view and every byte it will write inside the records, and runs the compiled class's
 * pre-filter or encode over it.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); the frame borrows the views' segments and the
 * records for one call. It owns no native memory, so closing releases nothing.
 */
final class GeneratedTopKStage implements TopKStage {

  private final CompiledOperatorStage compiled;
  private final TopKIR ir;
  private final OperatorFrame frame;

  GeneratedTopKStage(CompiledOperatorStage compiled, TopKIR ir) {
    this.compiled = compiled;
    this.ir = ir;
    this.frame = new OperatorFrame(ir.keys().size());
  }

  @Override
  public int keepFirstKeysAtMost(
      VectorView view, int[] positions, int count, MemorySegment records, long boundaryAt) {
    key(0, view, positions, count);
    // The null byte, then the key's word.
    int width = 1 + FixedWidthValues.fixedWidth(ir.keys().getFirst().form());
    if (boundaryAt < 0 || boundaryAt + width > records.byteSize()) {
      throw new IllegalStateException(
          "boundary key at "
              + boundaryAt
              + " is outside the run's "
              + records.byteSize()
              + " bytes");
    }
    frame.tuples = positions;
    frame.count = count;
    frame.records = records;
    frame.boundaryAt = boundaryAt;
    try {
      return compiled.keepFirstKeysAtMost(frame);
    } finally {
      frame.records = MemorySegment.NULL;
    }
  }

  @Override
  public void encode(
      VectorView[] views, int[][] keyRows, int count, MemorySegment records, long first) {
    if (views.length != ir.keys().size()) {
      throw new IllegalArgumentException(
          views.length + " key views for a stage of " + ir.keys().size() + " keys");
    }
    for (int k = 0; k < views.length; k++) {
      key(k, views[k], keyRows[k], count);
      frame.keyRows[k] = keyRows[k];
    }
    if (first < 0 || (first + count) * ir.recordBytes() > records.byteSize()) {
      throw new IllegalStateException(
          "records " + first + " to " + (first + count) + " are outside the run's buffer");
    }
    frame.count = count;
    frame.records = records;
    frame.first = first;
    try {
      compiled.encodeKeys(frame);
    } finally {
      frame.records = MemorySegment.NULL;
    }
  }

  /** Refreshes key {@code k} from {@code view}, whose rows {@code rows[0, count)} are read. */
  private void key(int k, VectorView view, int[] rows, int count) {
    // Selection positions ascend, and the pre-filter keeps their order, so the last is the
    // largest row read (no pass per batch).
    int last = count == 0 ? -1 : rows[count - 1];
    if (last >= view.count()) {
      throw new IllegalStateException(
          "key " + k + " row " + last + " is outside its view's " + view.count() + " rows");
    }
    frame.keyData[k] = view.data();
    frame.keyValidity[k] = view.validity();
    frame.keyOffsets[k] = view.offsets();
    frame.keyBase[k] = view.base();
    frame.keyMayHaveNulls[k] = view.mayHaveNulls();
  }

  @Override
  public void close() {}
}
