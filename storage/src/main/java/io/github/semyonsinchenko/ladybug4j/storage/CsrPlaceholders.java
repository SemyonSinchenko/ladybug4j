package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import java.util.Set;

/**
 * Deterministic placeholders for CSR operations outside the delivered read-only one-hop scope:
 * recursive/path expansion, relationship writes, checkpoint merging, index-backed access,
 * multi-inner collection scans, relationship-property predicates and predicate-filtered counts,
 * local/transaction-local rows, and update overlays.
 *
 * <p>Every operation fails before reading a page or allocating durable state. The runtime keeps
 * them behind this single boundary so a later stage can replace one behavior without changing the
 * native-shaped read contracts ({@link RelGroup}, {@link RelTable}, {@link RelTableScanState}).
 */
public final class CsrPlaceholders {

  /** The support entry for the CSR placeholder boundary. */
  static final SupportEntry SUPPORT =
      SupportEntry.placeholder(
          "storage",
          "CsrPlaceholders",
          "LBJ-storage-csr-placeholders",
          Set.of(StateOwnership.DURABLE, StateOwnership.EXECUTION_GLOBAL));

  private CsrPlaceholders() {}

  public static void recursivePath() {
    throw fail("recursive/path relationship expansion");
  }

  public static void writeRelationship() {
    throw fail("relationship writes");
  }

  public static void mergeCheckpoint() {
    throw fail("checkpoint merging");
  }

  public static void indexBackedScan() {
    throw fail("index-backed relationship access");
  }

  public static void multiInnerScan() {
    throw fail("multi-inner collection expansion within one scan");
  }

  public static void predicateScan() {
    throw fail("relationship-property predicate evaluation");
  }

  public static void predicateCount() {
    throw fail("predicate-filtered relationship counts");
  }

  public static void localRows() {
    throw fail("transaction-local relationship rows");
  }

  public static void transactionOverlay() {
    throw fail("relationship update overlays");
  }

  private static UnsupportedFeatureException fail(String operation) {
    return new UnsupportedFeatureException(
        SUPPORT,
        operation
            + " is not delivered by the read-only native CSR scope; no page is read and no durable "
            + "state is allocated");
  }
}
