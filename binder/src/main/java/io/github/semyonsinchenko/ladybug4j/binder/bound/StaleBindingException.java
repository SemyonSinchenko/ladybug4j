package io.github.semyonsinchenko.ladybug4j.binder.bound;

/**
 * A bound statement no longer matches the catalog snapshot or function registry it was bound
 * against. Carries the stable diagnostic {@code LBJ-binder-stale-binding}; nothing executes.
 */
public final class StaleBindingException extends RuntimeException {

  /** The stable diagnostic identifier. */
  public static final String DIAGNOSTIC_ID = "LBJ-binder-stale-binding";

  public StaleBindingException(String detail) {
    super(DIAGNOSTIC_ID + ": " + detail);
  }

  /** The stable diagnostic identifier. */
  public String diagnosticId() {
    return DIAGNOSTIC_ID;
  }
}
