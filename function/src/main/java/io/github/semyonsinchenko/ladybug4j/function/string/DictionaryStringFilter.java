package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;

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
  }

  private DictionaryStringFilter() {}

  /** Writes row values and Arrow-polarity validity into caller-owned nullable Boolean output. */
  public static void evaluate(
      Entries entries,
      int[] dictionaryIndexes,
      Predicate predicate,
      ValueVector output,
      StringKernelMetrics metrics) {
    requireArguments(entries, dictionaryIndexes, predicate, output, metrics);
    int entryCount = entries.entryCount();
    if (entryCount < 0) throw new IllegalArgumentException("negative entry count");
    validateIndexes(dictionaryIndexes, entryCount);
    if (dictionaryIndexes.length > output.capacity()) {
      throw new IllegalArgumentException("dictionary rows exceed output capacity");
    }
    output.setBaseAndCount(0, dictionaryIndexes.length);
    if (!entries.readableForWholeEvaluation()) {
      metrics.recordFallback("dictionary bytes unavailable for whole-evaluation lifetime");
      for (int row = 0; row < dictionaryIndexes.length; row++) {
        evaluateRow(entries, dictionaryIndexes[row], predicate, output, row, metrics);
      }
      output.clearPublicationTail();
      return;
    }

    metrics.recordDecision("dictionary distinct-entry scalar evaluation");
    java.util.HashMap<Integer, Boolean> entryValues = new java.util.HashMap<>();
    long nonNullRows = 0;
    long evaluatedEntries = 0;
    for (int row = 0; row < dictionaryIndexes.length; row++) {
      int entry = dictionaryIndexes[row];
      if (entries.isNull(entry)) {
        output.setNull(row);
        continue;
      }
      nonNullRows++;
      Boolean value = entryValues.get(entry);
      if (value == null && !entryValues.containsKey(entry)) {
        try (ByteStringView view = entries.openEntry(entry)) {
          view.confirmEncoding();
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

  private static void evaluateRow(
      Entries entries,
      int entry,
      Predicate predicate,
      ValueVector output,
      int row,
      StringKernelMetrics metrics) {
    if (entries.isNull(entry)) {
      output.setNull(row);
      return;
    }
    try (ByteStringView view = entries.openEntry(entry)) {
      view.confirmEncoding();
      output.setBoolean(row, predicate.test(view));
      output.setNonNull(row);
      metrics.recordScalarRow();
    }
  }

  private static void requireArguments(
      Entries entries,
      int[] dictionaryIndexes,
      Predicate predicate,
      ValueVector output,
      StringKernelMetrics metrics) {
    if (entries == null
        || dictionaryIndexes == null
        || predicate == null
        || output == null
        || metrics == null) {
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
