package io.github.semyonsinchenko.ladybug4j.function.string;

/** Evaluates a byte predicate once per readable dictionary entry and maps it to row results. */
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

  public record Result(boolean[] values, boolean[] validity) {
    public Result {
      values = values.clone();
      validity = validity.clone();
      if (values.length != validity.length)
        throw new IllegalArgumentException("result lengths differ");
    }

    @Override
    public boolean[] values() {
      return values.clone();
    }

    @Override
    public boolean[] validity() {
      return validity.clone();
    }
  }

  private DictionaryStringFilter() {}

  public static Result evaluate(
      Entries entries, int[] dictionaryIndexes, Predicate predicate, StringKernelMetrics metrics) {
    if (entries == null || dictionaryIndexes == null || predicate == null || metrics == null) {
      throw new IllegalArgumentException("dictionary filter arguments must be non-null");
    }
    int entryCount = entries.entryCount();
    if (entryCount < 0) throw new IllegalArgumentException("negative entry count");
    validateIndexes(dictionaryIndexes, entryCount);
    boolean[] values = new boolean[dictionaryIndexes.length];
    boolean[] validity = new boolean[dictionaryIndexes.length];
    if (!entries.readableForWholeEvaluation()) {
      metrics.recordFallback("dictionary bytes unavailable for whole-evaluation lifetime");
      for (int row = 0; row < dictionaryIndexes.length; row++) {
        int entry = dictionaryIndexes[row];
        if (entries.isNull(entry)) continue;
        try (ByteStringView view = entries.openEntry(entry)) {
          values[row] = predicate.test(view);
          validity[row] = true;
          metrics.recordScalarRow();
        }
      }
      return new Result(values, validity);
    }
    boolean[] entryValues = new boolean[entryCount];
    boolean[] entryValidity = new boolean[entryCount];
    for (int entry = 0; entry < entryCount; entry++) {
      if (entries.isNull(entry)) continue;
      try (ByteStringView view = entries.openEntry(entry)) {
        entryValues[entry] = predicate.test(view);
        entryValidity[entry] = true;
        metrics.recordScalarRow();
      }
    }
    for (int row = 0; row < dictionaryIndexes.length; row++) {
      int entry = dictionaryIndexes[row];
      values[row] = entryValues[entry];
      validity[row] = entryValidity[entry];
    }
    metrics.recordComparisonsAvoided(Math.max(0L, dictionaryIndexes.length - (long) entryCount));
    return new Result(values, validity);
  }

  private static void validateIndexes(int[] indexes, int entryCount) {
    for (int row = 0; row < indexes.length; row++) {
      if (indexes[row] < 0 || indexes[row] >= entryCount) {
        throw new IndexOutOfBoundsException("dictionary index " + indexes[row] + " at row " + row);
      }
    }
  }
}
