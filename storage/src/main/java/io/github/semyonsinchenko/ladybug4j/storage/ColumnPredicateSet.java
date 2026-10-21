package io.github.semyonsinchenko.ladybug4j.storage;

import java.util.ArrayList;
import java.util.List;

/**
 * The pushed predicates of one scanned column, mirroring the native {@code ColumnPredicateSet}: a
 * range is skipped only when at least one predicate proves it irrelevant, and a row survives only
 * when it satisfies every predicate.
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

  /** Whether one decoded value/null-marker pair survives every predicate. */
  public boolean matches(long value, boolean isNull) {
    for (ColumnPredicate predicate : predicates) {
      if (!(isNull ? predicate.matchesNull() : predicate.matchesValue(value))) {
        return false;
      }
    }
    return true;
  }

  /** Whether one decoded string value survives every predicate. */
  public boolean matchesString(byte[] utf8Bytes) {
    for (ColumnPredicate predicate : predicates) {
      if (predicate.stringConstant() != null && !predicate.matchesString(utf8Bytes)) {
        return false;
      }
    }
    return true;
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
