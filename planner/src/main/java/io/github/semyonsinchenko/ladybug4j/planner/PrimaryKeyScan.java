package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import java.util.Objects;

/**
 * Native {@code PrimaryKeyScanInfo} of an equality key: the scan looks {@code value} up in the
 * primary-key index instead of scanning, and replaces the {@code key = value} conjunct. Validation
 * requires a single-table node, its own primary-key property, and a non-null literal value; range
 * keys are not representable. With a {@code secondaryIndex} name it is native {@code
 * SecondaryIndexScanInfo} instead: {@code value} is looked up in that ART index of a
 * non-primary-key property, and every visible row with the key is scanned (change 129.3).
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record PrimaryKeyScan(
    PropertyExpression key, BoundExpression value, IndexAccessMode mode, String secondaryIndex) {

  public PrimaryKeyScan {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(value, "value");
    Objects.requireNonNull(mode, "mode");
    Objects.requireNonNull(secondaryIndex, "secondaryIndex");
  }

  /** A primary-key scan: native {@code PrimaryKeyScanInfo} with an equality key. */
  public PrimaryKeyScan(PropertyExpression key, BoundExpression value, IndexAccessMode mode) {
    this(key, value, mode, "");
  }

  /**
   * A secondary index scan over the named index (change 129.3): native {@code
   * SecondaryIndexScanInfo}, which native maps to the same {@code PrimaryKeyScanNodeTable}.
   */
  public static PrimaryKeyScan secondary(
      PropertyExpression key, BoundExpression value, IndexAccessMode mode, String index) {
    if (index.isEmpty()) {
      throw new IllegalArgumentException("a secondary index scan names its index");
    }
    return new PrimaryKeyScan(key, value, mode, index);
  }

  /** Whether this key scans a secondary index rather than the primary key. */
  public boolean secondary() {
    return !secondaryIndex.isEmpty();
  }

  /** The scan type this key gives its node scan. */
  public ScanNodeTableType scanType() {
    return secondary()
        ? ScanNodeTableType.SECONDARY_INDEX_SCAN
        : ScanNodeTableType.PRIMARY_KEY_SCAN;
  }

  /**
   * The explain line body, for example {@code PRIMARY_KEY_SCAN(_1_p.ID=7) mode=NATIVE} or {@code
   * SECONDARY_INDEX_SCAN(_1_p.firstName="Justine") index=Person_firstName_art mode=NATIVE}.
   */
  String render() {
    return scanType()
        + "("
        + key.uniqueName()
        + "="
        + value.render()
        + ")"
        + (secondary() ? " index=" + secondaryIndex : "")
        + " mode="
        + mode;
  }
}
