package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;

/**
 * Row predicates a node or relationship scan evaluates inside the scan before it decodes the rest
 * of its projection (late materialization). The predicates run in stages, cheapest first: the scan
 * decodes the slots of one stage at the rows that passed the stages before it, evaluates the stage,
 * and keeps the passing rows. Over a node scan the predicates are an optimization, not semantics:
 * the filters above re-apply every one, so a node source may ignore them. An extend owns its
 * predicates (change 135.2): a relationship source must apply them whenever {@link #active()}.
 *
 * <p>Lifetime: worker-local, one per scan; it borrows the scan's output chunk only during {@link
 * #filter}.
 */
public interface ScanRowFilter {

  /**
   * Whether the scan applies the predicates to its next batch; called once per batch. A filter
   * whose predicates keep most rows saves no decoding, so it may decline: the scan then decodes the
   * whole projection and the filters above do the filtering.
   */
  boolean active();

  /** The number of stages, at least one. */
  int stages();

  /** Whether stage {@code stage} reads output slot {@code slot}. */
  boolean reads(int stage, int slot);

  /** Whether any stage reads output slot {@code slot}. */
  boolean reads(int slot);

  /**
   * Evaluates stage {@code stage} over output rows {@code [0, count)} of {@code output}, whose
   * slots read by the stage hold the rows' values (base 0, count {@code count}) under an {@code
   * ALL} selection, and writes the ascending indices of the rows that pass into {@code kept[0,
   * result)}. A stage whose predicate may raise runs only after the stages that guard it, so it
   * sees only rows they kept; when it raises, the exception propagates out of the scan's batch and
   * no batch is published. The output's selection is unspecified afterwards; the scan republishes
   * it.
   */
  int filter(int stage, DataChunk output, int count, int[] kept);

  /**
   * Whether stage {@code stage} reads values of the extend's bound side that differ per served
   * parent (change 145.1); a relationship scan then evaluates it through {@link #filter(int,
   * DataChunk, int, int[], ServedParentRuns)}. A node scan never asks.
   */
  default boolean readsParents(int stage) {
    return false;
  }

  /**
   * {@link #filter(int, DataChunk, int, int[])} for a stage that {@link #readsParents reads
   * parents}: {@code parents} groups rows {@code [0, count)} by their served parent.
   */
  default int filter(int stage, DataChunk output, int count, int[] kept, ServedParentRuns parents) {
    throw new UnsupportedOperationException("stage " + stage + " reads no served parent");
  }
}
