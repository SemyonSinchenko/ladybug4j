package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The comparison rules of the LDBC compatibility check against native results rendered by {@code
 * lbug_value_to_string}. It mirrors the {@code NativeOracleTest} contract of {@code main} tests,
 * which cannot be shared: that class is test code, and {@code main} tests may not depend on {@code
 * benchmark}.
 *
 * <ul>
 *   <li>an unordered entry matches as a multiset of rendered rows;
 *   <li>a capped distinct (an entry naming an {@code uncapped} companion) matches its captured row
 *       count, has pairwise-distinct rows, and has every row in the companion, since native's
 *       choice of rows under a limit without {@code ORDER BY} is not a contract;
 *   <li>an ordered entry matches under the {@code processor/order-by} tie contract, using its
 *       {@code full} companion for tied runs at a window edge.
 * </ul>
 */
final class ResultComparator {

  private ResultComparator() {}

  /** A declared order key: the result column and its direction. */
  record OrderKey(int column, boolean descending) {}

  /**
   * The native result of one manifest entry.
   *
   * @param rows rendered rows; a null value is SQL NULL
   * @param ordered the order keys of an ordered entry, empty for an unordered one
   * @param uncapped the uncapped companion of a capped distinct, or null
   * @param full the full companion of an ordered window, or null
   */
  record Expected(
      String name, List<List<String>> rows, List<OrderKey> ordered, String uncapped, String full) {}

  /**
   * The first difference of {@code actual} from {@code expected}, or empty when it matches.
   * Companions resolve through {@code entries}; a missing companion is a difference.
   */
  static Optional<String> difference(
      Expected expected, Map<String, Expected> entries, List<List<String>> actual) {
    if (!expected.ordered().isEmpty()) {
      return orderedDifference(expected, entries, actual);
    }
    if (expected.uncapped() != null) {
      return cappedDifference(expected, entries, actual);
    }
    return multisetDifference(expected.rows(), actual);
  }

  private static Optional<String> multisetDifference(
      List<List<String>> expected, List<List<String>> actual) {
    if (expected.size() != actual.size()) {
      return Optional.of(
          "native returned " + expected.size() + " rows, ladybug4j " + actual.size());
    }
    List<List<String>> left = canonical(expected);
    List<List<String>> right = canonical(actual);
    for (int i = 0; i < left.size(); i++) {
      if (!left.get(i).equals(right.get(i))) {
        return Optional.of(
            "first differing row in sorted order: native "
                + left.get(i)
                + ", ladybug4j "
                + right.get(i));
      }
    }
    return Optional.empty();
  }

  private static Optional<String> cappedDifference(
      Expected expected, Map<String, Expected> entries, List<List<String>> actual) {
    Expected uncapped = entries.get(expected.uncapped());
    if (uncapped == null) {
      return Optional.of("its uncapped companion " + expected.uncapped() + " is missing");
    }
    if (expected.rows().size() != actual.size()) {
      return Optional.of(
          "native returned " + expected.rows().size() + " rows, ladybug4j " + actual.size());
    }
    Set<List<String>> seen = new HashSet<>();
    Set<List<String>> all = new HashSet<>(uncapped.rows());
    for (List<String> row : actual) {
      if (!seen.add(row)) {
        return Optional.of("row " + row + " repeats in a distinct result");
      }
      if (!all.contains(row)) {
        return Optional.of("row " + row + " is not a row of " + uncapped.name());
      }
    }
    return Optional.empty();
  }

  /**
   * The order-by tie contract (change 45 design D10) with the entry's declared keys:
   *
   * <ol>
   *   <li>{@code actual} is ordered by the keys, nulls last ascending and first descending;
   *   <li>its sequence of key tuples equals native's;
   *   <li>every tied run not at a window edge holds the same rows as native's;
   *   <li>a tied run at a window edge of an entry with a {@code full} companion holds a subset of
   *       that key's rows in the companion.
   * </ol>
   */
  private static Optional<String> orderedDifference(
      Expected expected, Map<String, Expected> entries, List<List<String>> actual) {
    List<OrderKey> keys = expected.ordered();
    for (int i = 1; i < actual.size(); i++) {
      for (OrderKey key : keys) {
        int order =
            compareRendered(actual.get(i - 1).get(key.column()), actual.get(i).get(key.column()));
        if (order != 0) {
          if (key.descending() ? order < 0 : order > 0) {
            return Optional.of(
                "rows " + actual.get(i - 1) + " and " + actual.get(i) + " are out of order");
          }
          break;
        }
      }
    }
    List<List<String>> expectedKeys = keyTuples(expected.rows(), keys);
    List<List<String>> actualKeys = keyTuples(actual, keys);
    if (expectedKeys.size() != actualKeys.size()) {
      return Optional.of(
          "native returned " + expectedKeys.size() + " rows, ladybug4j " + actualKeys.size());
    }
    for (int i = 0; i < expectedKeys.size(); i++) {
      if (!expectedKeys.get(i).equals(actualKeys.get(i))) {
        return Optional.of(
            "row " + i + " has order key " + actualKeys.get(i) + ", native " + expectedKeys.get(i));
      }
    }
    Expected full = expected.full() == null ? null : entries.get(expected.full());
    if (expected.full() != null && full == null) {
      return Optional.of("its full companion " + expected.full() + " is missing");
    }
    int start = 0;
    while (start < actual.size()) {
      List<String> key = actualKeys.get(start);
      int stop = start;
      while (stop < actual.size() && actualKeys.get(stop).equals(key)) {
        stop++;
      }
      boolean edge = start == 0 || stop == actual.size();
      if (full != null && edge) {
        List<List<String>> candidates = new ArrayList<>();
        for (List<String> row : full.rows()) {
          if (keyTuple(row, keys).equals(key)) {
            candidates.add(row);
          }
        }
        for (List<String> row : actual.subList(start, stop)) {
          if (!candidates.remove(row)) {
            return Optional.of("row " + row + " is not a row of its tied run in " + full.name());
          }
        }
      } else {
        Optional<String> run =
            multisetDifference(expected.rows().subList(start, stop), actual.subList(start, stop));
        if (run.isPresent()) {
          return Optional.of("tied run of " + key + ": " + run.get());
        }
      }
      start = stop;
    }
    return Optional.empty();
  }

  private static List<List<String>> keyTuples(List<List<String>> rows, List<OrderKey> keys) {
    List<List<String>> tuples = new ArrayList<>(rows.size());
    for (List<String> row : rows) {
      tuples.add(keyTuple(row, keys));
    }
    return tuples;
  }

  private static List<String> keyTuple(List<String> row, List<OrderKey> keys) {
    List<String> tuple = new ArrayList<>(keys.size());
    for (OrderKey key : keys) {
      tuple.add(row.get(key.column()));
    }
    return tuple;
  }

  /**
   * Native value order of two rendered values of one column: a null is greater than every value,
   * integers numerically, Booleans false first, and other text as UTF-8 bytes (ISO dates order as
   * text).
   */
  static int compareRendered(String left, String right) {
    if (left == null || right == null) {
      return left == null ? (right == null ? 0 : 1) : -1;
    }
    if (left.matches("-?\\d+") && right.matches("-?\\d+")) {
      return new BigDecimal(left).compareTo(new BigDecimal(right));
    }
    return Arrays.compareUnsigned(
        left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
  }

  /** Rows sorted with NULL first and values compared as text, so multisets compare as lists. */
  static List<List<String>> canonical(List<List<String>> rows) {
    List<List<String>> sorted = new ArrayList<>(rows);
    Comparator<List<String>> order =
        (left, right) -> {
          for (int i = 0; i < Math.min(left.size(), right.size()); i++) {
            String a = left.get(i);
            String b = right.get(i);
            int compared = a == null ? (b == null ? 0 : -1) : b == null ? 1 : a.compareTo(b);
            if (compared != 0) {
              return compared;
            }
          }
          return Integer.compare(left.size(), right.size());
        };
    sorted.sort(order);
    return sorted;
  }

  /**
   * The value at ({@code row}, {@code column}) as the native value printer renders it, or null for
   * NULL: DATE in ISO form, a timestamp as native's value text ({@code TimestampText}, wrapped as
   * native wraps an extreme SEC or MS value), BOOL as {@code True}/{@code False}, DOUBLE with
   * {@code %f}, an internal ID as {@code table:offset}, integers in decimal.
   *
   * @throws IllegalArgumentException for a column type no workload query returns, whose native
   *     rendering is not pinned
   */
  static String render(ResultBatch batch, int row, int column) {
    if (batch.isNull(row, column)) {
      return null;
    }
    return switch (batch.columnType(column)) {
      case BOOL -> batch.getBoolean(row, column) ? "True" : "False";
      case SERIAL, INT64, INT32, INT16, INT8, UINT32, UINT16, UINT8 ->
          Long.toString(batch.getLong(row, column));
      case UINT64 -> Long.toUnsignedString(batch.getLong(row, column));
      case INT128 -> batch.getBigInteger(row, column).toString();
      case DOUBLE -> renderDouble(batch.getDouble(row, column));
      case DATE -> LocalDate.ofEpochDay(batch.getLong(row, column)).toString();
      case TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ ->
          TimestampText.format(batch.columnType(column), batch.getLong(row, column));
      case INTERVAL ->
          IntervalText.format(batch.getInt128Low(row, column), batch.getInt128High(row, column));
      case STRING -> batch.getString(row, column);
      case INTERNAL_ID -> {
        InternalId id = batch.getInternalId(row, column);
        yield id.tableId() + ":" + id.offset();
      }
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          FLOAT,
          DECIMAL,
          UINT128,
          BLOB,
          LIST,
          ARRAY,
          STRUCT,
          MAP,
          UNION,
          POINTER,
          UUID,
          JSON ->
          throw new IllegalArgumentException(
              "no pinned native rendering for " + batch.columnType(column) + " results");
    };
  }

  /**
   * Native {@code std::to_string(double)}: {@code %f}, six decimals of the exact binary value
   * rounded half to even, as glibc prints it.
   */
  static String renderDouble(double value) {
    String digits = new BigDecimal(value).setScale(6, RoundingMode.HALF_EVEN).toPlainString();
    boolean negativeZero = Double.doubleToRawLongBits(value) < 0 && !digits.startsWith("-");
    return negativeZero ? "-" + digits : digits;
  }
}
