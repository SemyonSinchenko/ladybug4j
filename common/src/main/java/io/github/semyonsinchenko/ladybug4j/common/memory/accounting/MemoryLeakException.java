package io.github.semyonsinchenko.ladybug4j.common.memory.accounting;

import java.util.List;

/**
 * The deterministic diagnostic raised when a non-result scope closes with leases that escaped
 * normal close. Cleanup has already completed when this is raised; the exception identifies the
 * scope and the stable allocation identifiers of the escaped leases.
 */
public class MemoryLeakException extends RuntimeException {

  private final String scopeName;
  private final List<Long> allocationIds;

  public MemoryLeakException(String scopeName, List<Long> allocationIds) {
    super(
        "scope '"
            + scopeName
            + "' closed with "
            + allocationIds.size()
            + " leaked lease(s) for allocation(s) "
            + allocationIds);
    this.scopeName = scopeName;
    this.allocationIds = List.copyOf(allocationIds);
  }

  /** The name of the scope that reported the leak. */
  public String scopeName() {
    return scopeName;
  }

  /** The stable allocation identifiers of the escaped leases. */
  public List<Long> allocationIds() {
    return allocationIds;
  }
}
