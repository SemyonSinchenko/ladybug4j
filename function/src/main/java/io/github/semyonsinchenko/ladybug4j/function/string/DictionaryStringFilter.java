package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.WritableRegion;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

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

  private record CachedEncodingFacts(long generation, Map<Integer, StringEncodingFact> facts) {}

  private static final Map<Entries, CachedEncodingFacts> ENCODING_FACTS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private DictionaryStringFilter() {}

  /** Writes row values and Arrow-polarity validity into caller-owned nullable Boolean output. */
  public static void evaluate(
      Entries entries,
      int[] dictionaryIndexes,
      Predicate predicate,
      ValueVector output,
      StringKernelMetrics metrics) {
    try {
      requireArguments(entries, dictionaryIndexes, predicate, output, metrics);
      int entryCount = entries.entryCount();
      if (entryCount < 0) throw new IllegalArgumentException("negative entry count");
      validateIndexes(dictionaryIndexes, entryCount);
      Map<Integer, StringEncodingFact> encodingFacts = encodingFacts(entries);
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
              confirmEncoding(view, encodingFacts, entry);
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
      Map<Integer, StringEncodingFact> encodingFacts) {
    writes.checkWrite(row);
    if (entries.isNull(entry)) {
      output.setNull(row);
      return;
    }
    try (ByteStringView view = entries.openEntry(entry)) {
      confirmEncoding(view, encodingFacts, entry);
      output.setBoolean(row, predicate.test(view));
      output.setNonNull(row);
      metrics.recordScalarRow();
    }
  }

  private static Map<Integer, StringEncodingFact> encodingFacts(Entries entries) {
    synchronized (ENCODING_FACTS) {
      CachedEncodingFacts cached = ENCODING_FACTS.get(entries);
      long generation = entries.generation();
      if (cached == null || cached.generation() != generation) {
        cached = new CachedEncodingFacts(generation, new java.util.HashMap<>());
        ENCODING_FACTS.put(entries, cached);
      }
      return cached.facts();
    }
  }

  private static void confirmEncoding(
      ByteStringView view, Map<Integer, StringEncodingFact> encodingFacts, int entry) {
    StringEncodingFact fact;
    synchronized (encodingFacts) {
      fact = encodingFacts.get(entry);
      if (fact == null) {
        fact = view.confirmEncoding();
        encodingFacts.put(entry, fact);
        return;
      }
    }
    view.acceptConfirmedEncoding(fact);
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
