package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import java.util.Objects;

/**
 * Native {@code PrimaryKeyScanInfo} of an equality key: the scan looks {@code value} up in the
 * primary-key index instead of scanning, and replaces the {@code key = value} conjunct. Validation
 * requires a single-table node, its own primary-key property, and a non-null literal value; range
 * keys are not representable.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record PrimaryKeyScan(PropertyExpression key, BoundExpression value, IndexAccessMode mode) {

  public PrimaryKeyScan {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(value, "value");
    Objects.requireNonNull(mode, "mode");
  }

  /** The explain line body, for example {@code PRIMARY_KEY_SCAN(_1_p.ID=7) mode=NATIVE}. */
  String render() {
    return ScanNodeTableType.PRIMARY_KEY_SCAN
        + "("
        + key.uniqueName()
        + "="
        + value.render()
        + ") mode="
        + mode;
  }
}
