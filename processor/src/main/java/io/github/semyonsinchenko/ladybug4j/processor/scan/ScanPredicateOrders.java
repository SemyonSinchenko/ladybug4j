package io.github.semyonsinchenko.ladybug4j.processor.scan;

import java.util.concurrent.ConcurrentHashMap;

/**
 * The measured predicate orders of the scans of one prepared statement ({@link
 * ScanPredicateOrder}), keyed by the scan's planned predicates. A key is a plan object, so a
 * statement re-planned to another plan version starts that version's scans from their planned
 * order; the map holds at most one entry per scan of every plan version the statement ran.
 *
 * <p>Lifetime: one prepared statement, or one execution that runs without one; thread-safe.
 */
public final class ScanPredicateOrders {

  private final ConcurrentHashMap<ScanPredicates, ScanPredicateOrder> orders =
      new ConcurrentHashMap<>();

  /** The order of {@code predicates}, created in planned order at its first use. */
  ScanPredicateOrder of(ScanPredicates predicates) {
    return orders.computeIfAbsent(predicates, ScanPredicates::newOrder);
  }

  /** The order changes of every scan so far, for tests and profiles. */
  public long switches() {
    long switches = 0;
    for (ScanPredicateOrder order : orders.values()) {
      switches += order.switches();
    }
    return switches;
  }
}
