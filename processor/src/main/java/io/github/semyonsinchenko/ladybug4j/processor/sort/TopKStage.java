package io.github.semyonsinchenko.ladybug4j.processor.sort;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStage;
import java.lang.foreign.MemorySegment;

/**
 * The generated stage of one top-k sink: the leading-key boundary pre-filter and the encoding of
 * every order key of the kept rows, one pass per row, with the order-key definitions. Records equal
 * the interpreted {@code OrderKeys} encoding byte for byte; sorting, compaction and record
 * comparison stay the sink's own.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), as {@link OperatorStage}; its arguments are
 * borrowed for one call.
 */
public interface TopKStage extends OperatorStage {

  /**
   * Compacts {@code positions[0, count)} of {@code view}, the first key's values, to the rows whose
   * first key orders at or before the encoded first key at byte {@code boundaryAt} of {@code
   * records}, and returns how many it kept. Called only for a schema with {@link
   * OrderKeySchema#prefilter()}.
   */
  int keepFirstKeysAtMost(
      VectorView view, int[] positions, int count, MemorySegment records, long boundaryAt);

  /**
   * Encodes every key of rows {@code i < count} into record {@code first + i} of {@code records}:
   * key {@code k} of the value at {@code keyRows[k][i]} of {@code views[k]}. Positions and key rows
   * ascend, as selections do (the pre-filter keeps their order), so the last is the largest.
   */
  void encode(VectorView[] views, int[][] keyRows, int count, MemorySegment records, long first);
}
