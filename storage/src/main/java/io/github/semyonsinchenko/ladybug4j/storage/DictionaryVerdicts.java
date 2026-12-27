package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import java.lang.foreign.MemorySegment;

/**
 * The outcomes of one dictionary stage of a node scan ({@link ScanRowFilter#dictionarySlot}) for
 * the dictionary entries of the one string segment it last read: which entries were evaluated and
 * which of those passed, one bit each, plus the stage's outcome for a null value, which no segment
 * changes. An entry whose evaluation raised a value error is evaluated, fails, and keeps its error
 * until a row references it; the null value may keep one the same way. A different column or
 * segment clears the entry bits and errors; the arrays are reused and grow geometrically, so a scan
 * allocates per entry count, not per batch, and one error object per failing entry.
 *
 * <p>Lifetime: worker-local, one per stage of one open node scan; it borrows the scan's output
 * chunk and row filter only during a {@link Column#filterByDictionary} call.
 */
final class DictionaryVerdicts {

  private static final byte NULL_UNKNOWN = 0;
  private static final byte NULL_PASSES = 1;
  private static final byte NULL_FAILS = 2;
  private static final byte NULL_RAISES = 3;

  private ScanRowFilter rowFilter;
  private int stage;
  private DataChunk output;
  private int slot;
  private Column column;
  private int segment = -1;
  private long[] evaluated = new long[0];
  private long[] passed = new long[0];
  private byte nullVerdict = NULL_UNKNOWN;
  private RuntimeException nullFailure;
  // Failing entries in the order they failed, with their errors; few, so searched linearly.
  private long[] failedEntries = new long[0];
  private RuntimeException[] failures = new RuntimeException[0];
  private int failedCount;
  private int[] entryKept = HeapScratch.emptyInts();
  // One bit per entry of the dictionary being decided on: the referenced entries of one segment
  // run, set while counting or gathering them and cleared before the call returns.
  private long[] marks = new long[0];
  // The gathered entries of one segment run, ascending.
  private long[] gathered = new long[0];
  // Per segment run of one call: whether it evaluates its referenced entries only.
  private boolean[] runGathers = new boolean[0];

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
    java.util.Arrays.fill(failures, 0, failedCount, null);
    failedCount = 0;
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

  /**
   * Records entry {@code entry}, evaluated, as raising {@code failure} when a row references it.
   */
  void markFailed(long entry, RuntimeException failure) {
    if (failedCount == failedEntries.length) {
      int grown = Math.max(4, failedCount * 2);
      failedEntries = java.util.Arrays.copyOf(failedEntries, grown);
      failures = java.util.Arrays.copyOf(failures, grown);
    }
    failedEntries[failedCount] = entry;
    failures[failedCount++] = failure;
  }

  /** Whether any entry of the current segment failed. */
  boolean anyFailed() {
    return failedCount > 0;
  }

  /** The value error of {@code entry}, or null when its evaluation did not raise. */
  RuntimeException failure(long entry) {
    for (int i = 0; i < failedCount; i++) {
      if (failedEntries[i] == entry) {
        return failures[i];
      }
    }
    return null;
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

  /** Records that the stage raises {@code failure} for a null value, at its first null row. */
  void nullFails(RuntimeException failure) {
    nullVerdict = NULL_RAISES;
    nullFailure = failure;
  }

  /** The value error of a null value, or null when its evaluation did not raise. */
  RuntimeException nullFailure() {
    return nullVerdict == NULL_RAISES ? nullFailure : null;
  }

  /**
   * The number of distinct entries that rows {@code [from, to)} reference, by their {@code indexes}
   * (one 8-byte slot per row, validated) and {@code validity}, and that are not evaluated yet for
   * {@code segment} of {@code column}: every entry when the verdicts cover another segment.
   */
  int unevaluatedReferenced(
      Column column,
      int segment,
      long entries,
      MemorySegment indexes,
      MemorySegment validity,
      int from,
      int to) {
    boolean covered = covers(column, segment);
    ensureMarks(entries);
    int distinct = 0;
    for (int row = from; row < to; row++) {
      if (!Validity.isValid(validity, row)) {
        continue;
      }
      long entry = indexes.get(NativeLayouts.LE_LONG, (long) row * 8);
      if (covered && evaluated(entry)) {
        continue;
      }
      int word = (int) (entry >>> 6);
      long bit = 1L << entry;
      if ((marks[word] & bit) == 0) {
        marks[word] |= bit;
        distinct++;
      }
    }
    clearMarks(indexes, validity, from, to);
    return distinct;
  }

  /**
   * Gathers, ascending into {@link #gathered()}, the distinct entries rows {@code [from, to)}
   * reference that are not evaluated yet; the verdicts must cover the run's segment. Returns their
   * count.
   */
  int gatherUnevaluated(
      long entries, MemorySegment indexes, MemorySegment validity, int from, int to) {
    ensureMarks(entries);
    int firstWord = Integer.MAX_VALUE;
    int lastWord = -1;
    for (int row = from; row < to; row++) {
      if (!Validity.isValid(validity, row)) {
        continue;
      }
      long entry = indexes.get(NativeLayouts.LE_LONG, (long) row * 8);
      if (!evaluated(entry)) {
        int word = (int) (entry >>> 6);
        marks[word] |= 1L << entry;
        firstWord = Math.min(firstWord, word);
        lastWord = Math.max(lastWord, word);
      }
    }
    if (gathered.length < to - from) {
      gathered = new long[Math.max(to - from, gathered.length * 2)];
    }
    int count = 0;
    for (int word = firstWord; word <= lastWord; word++) {
      long bits = marks[word];
      marks[word] = 0L;
      while (bits != 0) {
        gathered[count++] = ((long) word << 6) + Long.numberOfTrailingZeros(bits);
        bits &= bits - 1;
      }
    }
    return count;
  }

  /** The entries {@link #gatherUnevaluated} gathered last. */
  long[] gathered() {
    return gathered;
  }

  /** Reusable per-run choices of one call, at least {@code runs} long. */
  boolean[] runGathers(int runs) {
    if (runGathers.length < runs) {
      runGathers = new boolean[Math.max(runs, runGathers.length * 2)];
    }
    return runGathers;
  }

  private void ensureMarks(long entries) {
    int words = Math.toIntExact((entries + 63) >>> 6);
    if (marks.length < words) {
      marks = new long[Math.max(words, marks.length * 2)];
    }
  }

  private void clearMarks(MemorySegment indexes, MemorySegment validity, int from, int to) {
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, row)) {
        long entry = indexes.get(NativeLayouts.LE_LONG, (long) row * 8);
        marks[(int) (entry >>> 6)] = 0L;
      }
    }
  }

  /** Reusable kept-value scratch of at least {@code values} entries. */
  int[] entryKept(int values, int capacity) {
    entryKept = HeapScratch.ensure(entryKept, values, capacity);
    return entryKept;
  }
}
