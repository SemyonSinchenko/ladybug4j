package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.HeapScratch;

/**
 * The outcomes of one dictionary stage of a node scan ({@link ScanRowFilter#dictionarySlot}) for
 * the dictionary entries of the one string segment it last read: which entries were evaluated and
 * which of those passed, one bit each, plus the stage's outcome for a null value, which no segment
 * changes. A different column or segment clears the entry bits; the arrays are reused and grow
 * geometrically, so a scan allocates per entry count, not per batch.
 *
 * <p>Lifetime: worker-local, one per stage of one open node scan; it borrows the scan's output
 * chunk and row filter only during a {@link Column#filterByDictionary} call.
 */
final class DictionaryVerdicts {

  private static final byte NULL_UNKNOWN = 0;
  private static final byte NULL_PASSES = 1;
  private static final byte NULL_FAILS = 2;

  private ScanRowFilter rowFilter;
  private int stage;
  private DataChunk output;
  private int slot;
  private Column column;
  private int segment = -1;
  private long[] evaluated = new long[0];
  private long[] passed = new long[0];
  private byte nullVerdict = NULL_UNKNOWN;
  private int[] entryKept = HeapScratch.emptyInts();

  /** Names the stage, and the output slot its dictionary entries are evaluated in, for a call. */
  void bind(ScanRowFilter rowFilter, int stage, DataChunk output, int slot) {
    this.rowFilter = rowFilter;
    this.stage = stage;
    this.output = output;
    this.slot = slot;
  }

  ScanRowFilter rowFilter() {
    return rowFilter;
  }

  int stage() {
    return stage;
  }

  DataChunk output() {
    return output;
  }

  int slot() {
    return slot;
  }

  /** Whether the entry bits are those of {@code segment} of {@code column}. */
  boolean covers(Column column, int segment) {
    return this.column == column && this.segment == segment;
  }

  /** Selects the entries of {@code segment} of {@code column}, clearing them when it changes. */
  void select(Column column, int segment, long entries) {
    if (this.column == column && this.segment == segment) {
      return;
    }
    this.column = column;
    this.segment = segment;
    int words = Math.toIntExact((entries + 63) >>> 6);
    if (evaluated.length < words) {
      int grown = Math.max(words, evaluated.length * 2);
      evaluated = new long[grown];
      passed = new long[grown];
    } else {
      java.util.Arrays.fill(evaluated, 0, words, 0L);
      java.util.Arrays.fill(passed, 0, words, 0L);
    }
  }

  boolean evaluated(long entry) {
    return (evaluated[(int) (entry >>> 6)] & (1L << entry)) != 0;
  }

  boolean passes(long entry) {
    return (passed[(int) (entry >>> 6)] & (1L << entry)) != 0;
  }

  /** The entries of {@code [first, last]} not evaluated yet. */
  long unevaluated(long first, long last) {
    long count = 0;
    for (long entry = first; entry <= last; entry++) {
      if (!evaluated(entry)) {
        count++;
      }
    }
    return count;
  }

  /** Records entries {@code [first, first + count)} as evaluated, none passing yet. */
  void markEvaluated(long first, int count) {
    for (long entry = first; entry < first + count; entry++) {
      evaluated[(int) (entry >>> 6)] |= 1L << entry;
    }
  }

  void markPassed(long entry) {
    passed[(int) (entry >>> 6)] |= 1L << entry;
  }

  boolean nullKnown() {
    return nullVerdict != NULL_UNKNOWN;
  }

  boolean nullPasses() {
    return nullVerdict == NULL_PASSES;
  }

  void nullVerdict(boolean passes) {
    nullVerdict = passes ? NULL_PASSES : NULL_FAILS;
  }

  /** Reusable kept-value scratch of at least {@code values} entries. */
  int[] entryKept(int values, int capacity) {
    entryKept = HeapScratch.ensure(entryKept, values, capacity);
    return entryKept;
  }
}
