package io.github.semyonsinchenko.ladybug4j.storage.model;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;

/**
 * Row predicates a node or relationship scan evaluates inside the scan before it decodes the rest
 * of its projection (late materialization). The predicates run in stages, in the order {@link
 * #stageAt} gives: the scan decodes the slots of one stage at the rows that passed the stages
 * before it, evaluates the stage, and keeps the passing rows. A sampled node scan's predicates are
 * an optimization, not semantics: the filters above re-apply every one, so a node source may ignore
 * them unless it reports {@code appliesRowFilter}. An owned node scan's and an extend's predicates
 * have no filter above: their source must apply them whenever {@link #active()}.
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

  /**
   * The stage the scan evaluates at position {@code position} of the current batch: over positions
   * 0 to {@code stages() - 1} a permutation of the stages, which changes only at a call of {@link
   * #active()}. The scan calls it once per position, in position order and before it decodes the
   * stage's slots, and passes the stage it returns to every per-stage method; state a scan keeps
   * per stage across batches is kept per returned stage. A stage that may raise is never placed
   * before a stage that guards it.
   */
  default int stageAt(int position) {
    return position;
  }

  /** Whether stage {@code stage} reads output slot {@code slot}. */
  boolean reads(int stage, int slot);

  /** Whether any stage reads output slot {@code slot}. */
  boolean reads(int slot);

  /**
   * Whether the scan writes output slot {@code slot} at the rows that pass. A slot only the
   * predicates read, under a filter applied to every batch, has no reader after them: a source may
   * then leave its values unwritten, as for {@code NodeTableSource.UNREAD_ID_COLUMN_ID}, while the
   * slot keeps its layout and the batch's row count.
   */
  default boolean emits(int slot) {
    return true;
  }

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
   * The one output slot stage {@code stage} tests for null when its predicate is {@code slot IS
   * NULL} or {@code slot IS NOT NULL} of a slot's value itself, or -1. A scan may then keep rows by
   * the slot's validity alone ({@link #keepsNulls}), reading no value, offset, dictionary entry or
   * child: the same rows as {@link #filter}. Such a stage never raises.
   */
  default int nullTestSlot(int stage) {
    return -1;
  }

  /** Whether null-test stage {@code stage} keeps the null rows ({@code IS NULL}). */
  default boolean keepsNulls(int stage) {
    return false;
  }

  /**
   * The one output slot stage {@code stage} reads when its predicate is a function of that slot's
   * {@code STRING} value alone, or -1. A node scan may then evaluate the stage once per distinct
   * dictionary value through {@link #filterValues} and keep each row by its value's outcome, which
   * gives the same rows as {@link #filter}. A predicate that may raise is evaluated per value too:
   * a value whose evaluation raises a value error ({@link #rowFailure}) keeps that error, and the
   * scan raises it at the first row, in row order, whose value it is, so values no row references
   * never raise and the first failing row is the one {@link #filter} would report.
   */
  default int dictionarySlot(int stage) {
    return -1;
  }

  /**
   * The error {@link #filter} raises at output row {@code row} for a value whose evaluation through
   * {@link #filterValues} raised {@code valueFailure}, or null when {@code valueFailure} is not a
   * value error (a memory limit, a cancellation or a defect) and must propagate at once. Built only
   * on the failure path.
   */
  default RuntimeException rowFailure(RuntimeException valueFailure, int row) {
    return null;
  }

  /**
   * Evaluates stage {@code stage}, whose {@link #dictionarySlot} is set, over values {@code [0,
   * count)} of that slot of {@code output} (base 0, {@code ALL} selection) and writes the ascending
   * indices of the values that pass into {@code kept[0, result)}. Unlike {@link #filter} the values
   * are not rows, so they are not counted.
   */
  default int filterValues(int stage, DataChunk output, int count, int[] kept) {
    throw new UnsupportedOperationException("stage " + stage + " has no dictionary slot");
  }

  /**
   * The byte-range form of stage {@code stage}, whose {@link #dictionarySlot} is set, or null: a
   * predicate that never raises, whose outcome for a null value is not to pass, and that the scan
   * may evaluate on the stored bytes of each row's value in place of {@link #filter}, keeping the
   * same rows. The scan then counts the rows through {@link #countRows}, and the slot holds no rows
   * afterwards.
   */
  default StringRangePredicate rangePredicate(int stage) {
    return null;
  }

  /**
   * Counts {@code count} rows of stage {@code stage} of which {@code passing} passed, for a stage
   * the scan evaluated through {@link #filterValues}: the counts {@link #filter} would have taken.
   */
  default void countRows(int stage, int count, int passing) {}

  /**
   * Whether stage {@code stage} reads values of the extend's bound side that differ per served
   * parent; a relationship scan then evaluates it through {@link #filter(int, DataChunk, int,
   * int[], ServedParentRuns)}. A node scan never asks.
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
