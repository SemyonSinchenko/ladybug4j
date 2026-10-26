package io.github.semyonsinchenko.ladybug4j.planner;

/**
 * A native planning error the client sees, carrying the full native message with its exception
 * prefix (for example the join-enumeration limit message).
 */
public final class PlannerException extends RuntimeException {

  public PlannerException(String message) {
    super(message);
  }
}
