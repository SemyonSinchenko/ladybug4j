package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * A rebuild admission failure; the store discloses SCAN rather than publishing partial bytes. A
 * budget denial (the governor's limit or the database budget) may succeed after the store evicted
 * its own idle rebuilt indexes; an entry-limit denial never can.
 */
final class IndexRebuildDeniedException extends RuntimeException {

  private final boolean budgetDenial;

  /** An entry-limit or key-size denial, which no eviction can resolve. */
  IndexRebuildDeniedException(String message, Throwable cause) {
    this(message, cause, false);
  }

  private IndexRebuildDeniedException(String message, Throwable cause, boolean budgetDenial) {
    super(message, cause);
    this.budgetDenial = budgetDenial;
  }

  /** A denial by the memory governor or the database budget. */
  static IndexRebuildDeniedException budget(String message, Throwable cause) {
    return new IndexRebuildDeniedException(message, cause, true);
  }

  /** Whether freeing budget bytes could let a retry succeed. */
  boolean budgetDenial() {
    return budgetDenial;
  }
}
