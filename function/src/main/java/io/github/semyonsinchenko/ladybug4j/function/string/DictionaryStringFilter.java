package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.WritableRegion;
import java.util.HashMap;
import java.util.Map;

/**
 * Evaluates a byte predicate once per referenced readable dictionary entry and maps row results.
 */
public final class DictionaryStringFilter {
  @FunctionalInterface
  public interface Predicate {
    boolean test(ByteStringView value);
  }

  public interface Entries {
    int entryCount();

    boolean isNull(int entryIndex);

    ByteStringView openEntry(int entryIndex);

    boolean readableForWholeEvaluation();

    /** Changes whenever this entry set is reused with different dictionary bytes. */
    long generation();
  }

  /**
   * Caller-owned memoization of dictionary entry encoding facts. Facts reset when the entry-set
   * identity or its generation changes, so pooled or reused dictionaries cannot carry facts into
   * different bytes.
   */
  public static final class EncodingFacts {
    private Entries entries;
    private long generation;
    private boolean initialized;
    private final Map<Integer, StringEncodingFact> facts = new HashMap<>();

    /** Returns the fact for {@code entry}, or null when it has not been confirmed yet. */
    public synchronized StringEncodingFact get(Entries entries, int entry) {
      refresh(entries);
      return facts.get(entry);
    }

    /** Records a confirmed fact for {@code entry}. */
    public synchronized void put(Entries entries, int entry, StringEncodingFact fact) {
      refresh(entries);
      facts.put(entry, fact);
    }

    private void refresh(Entries entries) {
      if (entries == null) {
        throw new IllegalArgumentException("entries");
      }
      long currentGeneration = entries.generation();
      if (!initialized || this.entries != entries || generation != currentGeneration) {
        this.entries = entries;
        this.generation = currentGeneration;
        facts.clear();
        initialized = true;
      }
    }
  }

  private DictionaryStringFilter() {}

  /** Writes row values and Arrow-polarity validity into caller-owned nullable Boolean output. */
  public static void evaluate(
      Entries entries,
      int[] dictionaryIndexes,
      Predicate predicate,
      ValueVector output,
      StringKernelMetrics metrics) {
    evaluate(entries, dictionaryIndexes, predicate, output, metrics, new EncodingFacts());
  }

  /**
   * Evaluates with a caller-owned encoding-fact cache. Reuse one {@link EncodingFacts} for repeated
   * evaluations of the same dictionary; the cache resets when the entry-set identity or generation
   * changes.
   *
   * @throws IllegalArgumentException if the output window does not start at base 0
   */
  public static void evaluate(
      Entries entries,
      int[] dictionaryIndexes,
      Predicate predicate,
      ValueVector output,
      StringKernelMetrics metrics,
      EncodingFacts encodingFacts) {
    rejectNonZeroBase(output);
    try {
      requireArguments(entries, dictionaryIndexes, predicate, output, metrics, encodingFacts);
      int entryCount = entries.entryCount();
      if (entryCount < 0) throw new IllegalArgumentException("negative entry count");
      validateIndexes(dictionaryIndexes, entryCount);
      if (dictionaryIndexes.length > output.capacity()) {
        throw new IllegalArgumentException("dictionary rows exceed output capacity");
      }
      try (WritableRegion writes = output.openWrite(0, dictionaryIndexes.length)) {
        output.setBaseAndCount(0, dictionaryIndexes.length);
        if (!entries.readableForWholeEvaluation()) {
          metrics.recordFallback("dictionary bytes unavailable for whole-evaluation lifetime");
          for (int row = 0; row < dictionaryIndexes.length; row++) {
            evaluateRow(
                entries,
                dictionaryIndexes[row],
                predicate,
                output,
                writes,
                row,
                metrics,
                encodingFacts);
          }
          output.clearPublicationTail();
          return;
        }

        metrics.recordDecision("dictionary distinct-entry scalar evaluation");
        java.util.HashMap<Integer, Boolean> entryValues = new java.util.HashMap<>();
        long nonNullRows = 0;
        long evaluatedEntries = 0;
        for (int row = 0; row < dictionaryIndexes.length; row++) {
          writes.checkWrite(row);
          int entry = dictionaryIndexes[row];
          if (entries.isNull(entry)) {
            output.setNull(row);
            continue;
          }
          nonNullRows++;
          Boolean value = entryValues.get(entry);
          if (value == null && !entryValues.containsKey(entry)) {
            try (ByteStringView view = entries.openEntry(entry)) {
              confirmEncoding(view, encodingFacts, entries, entry);
              value = predicate.test(view);
              entryValues.put(entry, value);
              evaluatedEntries++;
              metrics.recordScalarRow();
            }
          }
          output.setBoolean(row, value);
          output.setNonNull(row);
        }
        metrics.recordComparisonsAvoided(nonNullRows - evaluatedEntries);
        output.clearPublicationTail();
      }
    } catch (RuntimeException | Error failure) {
      if (output != null && !output.isClosed()) output.setBaseAndCount(0, 0);
      throw failure;
    }
  }

  private static void evaluateRow(
      Entries entries,
      int entry,
      Predicate predicate,
      ValueVector output,
      WritableRegion writes,
      int row,
      StringKernelMetrics metrics,
      EncodingFacts encodingFacts) {
    writes.checkWrite(row);
    if (entries.isNull(entry)) {
      output.setNull(row);
      return;
    }
    try (ByteStringView view = entries.openEntry(entry)) {
      confirmEncoding(view, encodingFacts, entries, entry);
      output.setBoolean(row, predicate.test(view));
      output.setNonNull(row);
      metrics.recordScalarRow();
    }
  }

  private static void confirmEncoding(
      ByteStringView view, EncodingFacts encodingFacts, Entries entries, int entry) {
    StringEncodingFact fact = encodingFacts.get(entries, entry);
    if (fact == null) {
      fact = view.confirmEncoding();
      encodingFacts.put(entries, entry, fact);
      return;
    }
    view.acceptConfirmedEncoding(fact);
  }

  private static void rejectNonZeroBase(ValueVector output) {
    if (output != null && output.base() != 0) {
      throw new IllegalArgumentException("dictionary output must start at base 0");
    }
  }

  private static void requireArguments(
      Entries entries,
      int[] dictionaryIndexes,
      Predicate predicate,
      ValueVector output,
      StringKernelMetrics metrics,
      EncodingFacts encodingFacts) {
    if (entries == null
        || dictionaryIndexes == null
        || predicate == null
        || output == null
        || metrics == null
        || encodingFacts == null) {
      throw new IllegalArgumentException("dictionary filter arguments must be non-null");
    }
    if (output.layout().form() != VectorLayout.Form.BOOLEAN || !output.layout().nullable()) {
      throw new IllegalArgumentException("dictionary output must be a nullable Boolean vector");
    }
  }

  private static void validateIndexes(int[] indexes, int entryCount) {
    for (int row = 0; row < indexes.length; row++) {
      if (indexes[row] < 0 || indexes[row] >= entryCount) {
        throw new IndexOutOfBoundsException("dictionary index " + indexes[row] + " at row " + row);
      }
    }
  }
}
