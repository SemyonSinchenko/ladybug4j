package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.OperatorFrame;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.KeyHashStage;

/**
 * One worker's generated key hashing (change 136): it refreshes its {@link OperatorFrame} from the
 * operator's key views once per batch, after checking that every row it will read lies inside its
 * view, and runs the compiled class's hash phase over it.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); the frame borrows the views' segments for one
 * call. It owns no native memory, so closing releases nothing.
 */
final class GeneratedKeyHashStage implements KeyHashStage {

  private final CompiledOperatorStage compiled;
  private final OperatorFrame frame;

  private GeneratedKeyHashStage(CompiledOperatorStage compiled, int keys) {
    this.compiled = compiled;
    this.frame = new OperatorFrame(keys);
  }

  /** One worker's stage over {@code compiled}, a stateless class of {@code keys} keys. */
  static GeneratedKeyHashStage create(CompiledOperatorStage compiled, int keys) {
    return new GeneratedKeyHashStage(compiled, keys);
  }

  @Override
  public void hashKeys(
      VectorView[] keys, int[] keyFlat, int[] tuples, int count, VectorView hashes) {
    if (keys.length != frame.keyData.length) {
      throw new IllegalArgumentException(
          keys.length + " key views for a stage of " + frame.keyData.length + " keys");
    }
    // Selection positions ascend, so the last is the largest row read (no pass per batch).
    int lastTuple = count == 0 ? -1 : tuples[count - 1];
    for (int k = 0; k < keys.length; k++) {
      VectorView view = keys[k];
      int lastRow = keyFlat[k] >= 0 ? keyFlat[k] : lastTuple;
      if (lastRow >= view.count()) {
        throw new IllegalStateException(
            "key " + k + " row " + lastRow + " is outside its view's " + view.count() + " rows");
      }
      frame.keyData[k] = view.data();
      frame.keyValidity[k] = view.validity();
      frame.keyOffsets[k] = view.offsets();
      frame.keyTableIds[k] = view.tableIds();
      frame.keyIdOffsets[k] = view.idOffsets();
      frame.keyBase[k] = view.base();
      frame.keyMayHaveNulls[k] = view.mayHaveNulls();
      frame.keyFlat[k] = keyFlat[k];
    }
    if (lastTuple >= hashes.count()) {
      throw new IllegalStateException(
          "tuple row " + lastTuple + " is outside the hash view's " + hashes.count() + " rows");
    }
    frame.tuples = tuples;
    frame.count = count;
    // Ascending unique tuples span exactly count rows only when they are one contiguous range.
    frame.tuplesFrom = count > 0 && lastTuple - tuples[0] == count - 1 ? tuples[0] : -1;
    frame.hashData = hashes.data();
    frame.hashBase = hashes.base();
    compiled.hashKeys(frame);
  }

  @Override
  public void close() {}
}
