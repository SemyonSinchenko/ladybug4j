package io.github.semyonsinchenko.ladybug4j.storage.model;

import java.util.ArrayList;
import java.util.List;

/**
 * The pushed predicates of one scanned column, mirroring the native {@code ColumnPredicateSet}: a
 * range is skipped only when at least one predicate proves it irrelevant.
 *
 * <p>Lifetime: immutable scan configuration ({@code IMMUTABLE_PLAN}).
 */
public final class ColumnPredicateSet {

  private final List<ColumnPredicate> predicates;

  /** The empty set. */
  public static final ColumnPredicateSet EMPTY = new ColumnPredicateSet(List.of());

  private ColumnPredicateSet(List<ColumnPredicate> predicates) {
    this.predicates = List.copyOf(predicates);
  }

  /** A set carrying {@code predicates}. */
  public static ColumnPredicateSet of(List<ColumnPredicate> predicates) {
    if (predicates == null || predicates.isEmpty()) {
      return EMPTY;
    }
    return new ColumnPredicateSet(predicates);
  }

  /** Whether no predicate was pushed. */
  public boolean isEmpty() {
    return predicates.isEmpty();
  }

  /** The pushed predicates in push order. */
  public List<ColumnPredicate> predicates() {
    return predicates;
  }

  /**
   * The zone-map check of one value-statistics range: {@code null} bounds never skip. Value
   * predicates and null predicates must be checked against their own statistics; this covers value
   * bounds.
   */
  public ColumnPredicate.ZoneMapCheckResult checkZoneMap(Long min, Long max) {
    for (ColumnPredicate predicate : predicates) {
      if (predicate.checkZoneMap(min, max).skipScan()) {
        return ColumnPredicate.ZoneMapCheckResult.SKIP_SCAN;
      }
    }
    return ColumnPredicate.ZoneMapCheckResult.ALWAYS_SCAN;
  }

  /** Whether one predicate proves no row of the integer bounds {@code [min, max]} matches. */
  public boolean skipsIntegerRange(long min, long max) {
    for (int i = 0; i < predicates.size(); i++) {
      if (predicates.get(i).skipsIntegerRange(min, max)) {
        return true;
      }
    }
    return false;
  }

  /** Whether one predicate proves no row of the floating bounds {@code [min, max]} matches. */
  public boolean skipsFloatingRange(double min, double max) {
    for (int i = 0; i < predicates.size(); i++) {
      if (predicates.get(i).skipsFloatingRange(min, max)) {
        return true;
      }
    }
    return false;
  }

  /** Whether one predicate proves no row of the signed 128-bit bounds matches. */
  public boolean skipsWideRange(long minLow, long minHigh, long maxLow, long maxHigh) {
    for (int i = 0; i < predicates.size(); i++) {
      if (predicates.get(i).skipsWideRange(minLow, minHigh, maxLow, maxHigh)) {
        return true;
      }
    }
    return false;
  }

  /** The zone-map check against null statistics of one range. */
  public ColumnPredicate.ZoneMapCheckResult checkNullZoneMap(
      boolean hasNullChunk, int nullConstantBit) {
    for (ColumnPredicate predicate : predicates) {
      if (predicate.checkNullZoneMap(hasNullChunk, nullConstantBit).skipScan()) {
        return ColumnPredicate.ZoneMapCheckResult.SKIP_SCAN;
      }
    }
    return ColumnPredicate.ZoneMapCheckResult.ALWAYS_SCAN;
  }

  /** Stable rendering like the native {@code ColumnPredicateSet::toString}. */
  @Override
  public String toString() {
    if (predicates.isEmpty()) {
      return "";
    }
    List<String> parts = new ArrayList<>(predicates.size());
    for (ColumnPredicate predicate : predicates) {
      parts.add(predicate.toString());
    }
    return String.join(" AND ", parts);
  }
}
